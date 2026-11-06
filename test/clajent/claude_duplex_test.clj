(ns clajent.claude-duplex-test
  (:require [clojure.string]
            [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.claude-duplex :as duplex]
            [clajent.internal.owned-stdio :as stdio]
            [clajent.internal.jsonl :as jsonl]
            [clajent.process-test :as fixture]
            [clajent.python-fixtures :as python]))

(def binary (python/fixture "claude_duplex.py"))
(defn cause [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn wait-startup-frames!
  "The fixture touches `ready` after writing its startup frames, which can be
  before the reader queues them. With prompts on it writes init, future_event,
  permission-1 and an orphan control_response. A turn started before the reader
  reaches permission-1 would observe it as its own pending request."
  [conn n]
  (loop [i 0]
    (when (< (:queued-messages (stdio/snapshot conn)) n)
      (when (> i 400) (throw (ex-info "Startup frames not queued" (stdio/snapshot conn))))
      (Thread/sleep 5) (recur (inc i)))))

(defmacro with-peer [[conn cwd settings permission?] & body]
  `(fixture/with-fixture [~cwd ~settings]
     (.setExecutable (io/file binary) true)
     (let [~conn (duplex/open! {:binary binary :cwd ~cwd :permission-prompts? ~permission?})]
       (try (fixture/wait-ready! ~cwd) ~@body
            (finally (duplex/close! ~conn) (deref (:done ~conn) 5000 nil))))))

(defn drain! [conn]
  (loop [frames []]
    (if-let [frame (duplex/next-message! conn 20)] (recur (conj frames frame)) frames)))

(deftest strict-native-envelope-shapes-and-presence
  (doseq [[raw reason] [["{}" :invalid-type] ["[]" :not-an-object] ["null" :not-an-object]
                       ["{} {}" :invalid-json] ["{\"type\":\"x\ny\"}" :invalid-json]
                       ["{\"type\":42}" :invalid-type]
                       ["{\"type\":\"control_request\",\"request_id\":3,\"request\":{\"subtype\":\"x\"}}" :invalid-control-request]
                       ["{\"type\":\"control_request\",\"request_id\":\"r\",\"request\":{}}" :invalid-control-request]
                       ["{\"type\":\"control_request\",\"request_id\":\"r\",\"request\":{\"subtype\":\"can_use_tool\"}}" :invalid-permission-request]
                       ["{\"type\":\"control_response\",\"response\":{\"request_id\":\"r\",\"subtype\":\"error\"}}" :invalid-control-response]]]
    (is (= reason (:reason (cause #(duplex/parse-frame raw))))))
  (let [request {"type" "control_request" "request_id" "r" "request" {"subtype" "future-control"}}
        frame (duplex/parse-frame (json/write-str request))]
    (is (= :control-request (:type frame)))
    (is (= request (:native frame)))
    (is (not (contains? (:request frame) "input"))))
  (doseq [input [nil {"text" "λ"}]]
    (let [request {"type" "control_request" "request_id" "r"
                   "request" {"subtype" "can_use_tool" "tool_name" "FixtureTool" "input" input}}
          frame (duplex/parse-frame (json/write-str request))]
      (is (= request (:native frame)))
      (is (contains? (:request frame) "input"))
      (is (= input (get-in frame [:request "input"])))))
  (doseq [subtype ["success" "error" "future-response"]]
    (let [response {"type" "control_response" "response" {"subtype" subtype "request_id" "r" "error" nil}}
          frame (duplex/parse-frame (json/write-str response))]
      (is (= :control-response (:type frame)))
      (is (= response (:native frame)))))
  (is (= :event (:type (duplex/parse-frame "{\"type\":\"future_event\",\"kept\":null}")))))

(deftest pinned-launch-open-stdin-and-explicit-permission-exposure
  (doseq [permission? [false true]]
    (with-peer [conn cwd {} permission?]
      (is (= (duplex/argv {:permission-prompts? permission?})
             (json/read-str (slurp (io/file cwd "argv.json")))))
      (is (= :ready (:phase (duplex/snapshot conn))))
      (let [frames (drain! conn)
            requests (filter #(= :control-request (:type %)) frames)]
        (is (= (if permission? 4 3) (count frames)))
        (is (= (if permission? 1 0) (count requests)))
        (is (= "orphan" (:id (last frames))))
        (is (= "future_event" (:event-type (second frames))))
        (when permission?
          (is (= "permission-1" (:id (first requests))))
          (is (= "λ" (get-in (first requests) [:request "input" "literal"])))))
      (is (not (.exists (io/file cwd "seen.jsonl"))))
      (is (true? (fixture/fixture-alive? cwd)))
      (let [input {"type" "user" "message" {"role" "user" "content" "λ\n$(literal)"}
                   "parent_tool_use_id" nil}
            write (duplex/write! conn input)]
        (is (= :written (:status (deref write 2000 ::stuck))))
        (is (= input (get-in (duplex/next-message! conn 1000) [:native "input"])))
        (is (= input (json/read-str (clojure.string/trim (slurp (io/file cwd "seen.jsonl")))))))
      (is (true? (fixture/fixture-alive? cwd)))
      (is (= :written (:status (deref (duplex/write! conn {"type" "fixture/second"}) 2000 ::stuck))))
      (is (= "fixture/second" (get-in (duplex/next-message! conn 1000) [:native "input" "type"]))))))

(deftest malformed-eof-and-oversized-input-stop-and-reap-the-owned-peer
  (doseq [[settings action kind reason]
          [[{} "eof" :transport :eof]
           [{} "invalid" :protocol :invalid-json]
           [{"frame" "{\"type\":\"control_response\",\"response\":{}}"} "invalid" :protocol :invalid-control-response]
           [{} "oversized" :output-limit :frame-too-large]]]
    (with-peer [conn cwd settings false]
      (drain! conn)
      (let [write (duplex/write! conn {"type" "fixture/trigger" "action" action})
            result (deref (:done conn) 4000 ::stuck)
            frozen (duplex/snapshot conn)]
        (is (= :closed (:phase result)))
        (is (= kind (get-in result [:close-error :kind])))
        (is (= reason (get-in result [:close-error :reason])))
        (is (= :claude-duplex (get-in result [:close-error :transport])))
        (is (realized? write))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (= (:close-error result) (cause #(duplex/write! conn {"type" "late"}))))
        (is (nil? (duplex/close! conn)))
        (Thread/sleep 30)
        (is (= frozen (duplex/snapshot conn)))
        (when (= action "eof") (is (clojure.string/includes? (:stderr result) "synthetic duplex EOF")))))))

(deftest message-overflow-is-explicit-and-permissions-never-auto-answer
  (with-peer [conn cwd {} true]
    (duplex/write! conn {"type" "fixture/flood" "action" "flood"})
    (let [result (deref (:done conn) 4000 ::stuck)]
      (is (= :capacity (get-in result [:close-error :kind])))
      (is (= :message-overflow (get-in result [:close-error :reason])))
      (is (= 64 (:queued-messages (duplex/snapshot conn))))
      (is (= 1 (count (clojure.string/split-lines (slurp (io/file cwd "seen.jsonl"))))))
      (is (false? (fixture/fixture-alive? cwd))))))

(deftest outgoing-rejection-and-broken-stdin
  (is (= :invalid-input (:kind (cause #(duplex/write! {:transport :codex-app-server} {"type" "user"})))))
  (with-peer [conn cwd {} false]
    (drain! conn)
    (doseq [input [["not object"] {:keyword "bad"} {"bad" (Object.)}]]
      (is (= :invalid-input (:kind (cause #(duplex/write! conn input))))))
    (let [rejected (cause #(duplex/write! conn {"type" "fixture" "text" (apply str (repeat jsonl/frame-limit-bytes "x"))}))]
      (is (= :write-too-large (:reason rejected)))
      (is (= :claude-duplex (:transport rejected))))
    (is (= :ready (:phase (duplex/snapshot conn))))
    (is (not (.exists (io/file cwd "seen.jsonl")))))
  (with-peer [conn cwd {"mode" "broken-stdin"} false]
    (let [write (duplex/write! conn {"type" "fixture" "text" (apply str (repeat 500000 "x"))})
          result (deref (:done conn) 4000 ::stuck)]
      (is (= :closed (:status (deref write 1000 ::stuck))))
      (is (true? (:attempted? @write)))
      (is (= :stdin (get-in result [:close-error :reason])))
      (is (false? (fixture/fixture-alive? cwd))))))

(deftest invalid-launch-options-do-not-start-a-child
  (fixture/with-fixture [cwd {}]
    (doseq [opts [{:argv ["--dangerously-skip-permissions"]} {:permission-prompts? nil}
                  {:permission-prompts? "yes"} {:cwd "relative"} {:binary ""}]]
      (is (= :invalid-input (:kind (cause #(duplex/open! (merge {:binary binary :cwd cwd} opts)))))))
    (is (not (.exists (io/file cwd "pid"))))))

(deftest concurrent-writes-remain-separate-json-lines
  (with-peer [conn cwd {} false]
    (drain! conn)
    (let [gate (promise)
          tasks (mapv (fn [n] (future @gate (duplex/write! conn {"type" "fixture" "n" n "text" "λ\ntext"})))
                      (range 16))]
      (deliver gate true)
      (doseq [task tasks]
        (is (= :written (:status (deref (deref task 2000 ::stuck) 2000 ::stuck)))))
      (let [frames (mapv (fn [_] (duplex/next-message! conn 1000)) (range 16))]
        (is (= (set (range 16)) (set (map #(get-in % [:native "input" "n"]) frames))))
        (is (every? #(= "λ\ntext" (get-in % [:native "input" "text"])) frames)))
      (is (= 16 (count (clojure.string/split-lines (slurp (io/file cwd "seen.jsonl")))))))))

(defn wait-writer! [conn]
  (loop [n 0]
    (cond (= 1 (:attempted-write-count (duplex/snapshot conn))) true
          (> n 400) (throw (ex-info "Writer gate not reached" {}))
          :else (do (Thread/sleep 5) (recur (inc n))))))

(deftest saturated-writes-reject-without-close-and-all-waiters-resolve-on-close
  (with-peer [conn cwd {} false]
    (drain! conn)
    (is (= :written (:status (deref (duplex/write! conn {"type" "fixture" "action" "pause"}) 2000 ::stuck))))
    (fixture/wait-file! cwd "paused")
    (is (= "fixture/paused" (:event-type (duplex/next-message! conn 1000))))
    (let [active (duplex/write! conn {"type" "fixture" "text" (apply str (repeat 1000000 "x"))})]
      (wait-writer! conn)
      (is (= ::waiting (deref active 20 ::waiting)))
      (let [queued (mapv #(duplex/write! conn {"type" "fixture" "n" %}) (range stdio/write-capacity))
            rejected (cause #(duplex/write! conn {"type" "fixture/overflow"}))]
        (is (= :write-overflow (:reason rejected)))
        (is (= 64 (:queued-writes (duplex/snapshot conn))))
        (is (= 65 (:pending-write-count (duplex/snapshot conn))))
        (is (= :ready (:phase (duplex/snapshot conn))))
        (is (= true (deref (future (duplex/close! conn)) 500 ::stuck)))
        (is (= :closed (:status (deref active 1000 ::stuck))))
        (is (true? (:attempted? @active)))
        (is (every? #(= {:status :closed :attempted? false
                        :error {:kind :cancelled :transport :claude-duplex :reason :local-close}}
                       (deref % 1000 ::stuck)) queued))
        (is (= :closed (:phase (deref (:done conn) 4000 ::stuck))))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (= 1 (count (clojure.string/split-lines (slurp (io/file cwd "seen.jsonl"))))))
        (is (= 0 (:pending-write-count (duplex/snapshot conn))))))))
