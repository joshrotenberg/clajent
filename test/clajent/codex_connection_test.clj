(ns clajent.codex-connection-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.jsonl :as jsonl]
            [clajent.process-test :as fixture]))

(def binary (.getCanonicalPath (io/file "test/fixtures/app_server.py")))
(def client {"clientInfo" {"name" "clajent-fixture" "version" "0.0"}})

(defmacro with-peer [[conn cwd settings] & body]
  `(fixture/with-fixture [~cwd ~settings]
     (.setExecutable (io/file binary) true)
     (let [~conn (connection/open! {:binary binary :cwd ~cwd})]
       (try ~@body
            (finally (connection/close! ~conn) (deref (:done ~conn) 5000 nil))))))

(defn init! [conn cwd]
  (let [reply (connection/initialize! conn client 2000)]
    (fixture/wait-ready! cwd)
    reply))

(defn seen [cwd]
  (mapv json/read-str (clojure.string/split-lines (slurp (io/file cwd "seen.jsonl")))))

(deftest handshake-and-concurrent-json-line-writes
  (with-peer [conn cwd {}]
    (is (= :ok (:status (init! conn cwd))))
    (is (= :ready (:phase (connection/snapshot conn))))
    (is (= ["initialize" "initialized"] (mapv #(get % "method") (seen cwd))))
    (is (= client (get (first (seen cwd)) "params")))
    (is (= "future/interleaved" (:method (connection/next-message! conn 1000))))
    (is (= "fixture/ready" (:method (connection/next-message! conn 1000))))
    (let [gate (promise)
          jobs (mapv (fn [n] (future @gate (connection/request! conn "echo"
                                                             {"n" n "text" "λ\n$(literal)"}))) (range 16))]
      (deliver gate true)
      (let [requests (mapv #(deref % 2000 ::stuck) jobs)]
        (is (= 16 (count (set (map :id requests)))))
        (doseq [[n req] (map-indexed vector requests)]
          (is (= :written (:status (deref (:written req) 2000 ::stuck))))
          (is (= {"n" n "text" "λ\n$(literal)"} (:result (deref (:reply req) 2000 ::stuck)))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 18 (count (seen cwd))))))
    (let [req (connection/request! conn "approval" {})]
      (is (= :ok (:status (deref (:reply req) 2000 ::stuck))))
      (let [messages (loop [frames []]
                       (if-let [frame (connection/next-message! conn 50)]
                         (recur (conj frames frame)) frames))
            approval (first (filter #(= :request (:type %)) messages))]
        (is (= "approval-1" (:id approval)))
        (is (= "item/commandExecution/requestApproval" (:method approval)))
        (is (= "approval" (get (last (seen cwd)) "method")))))))

(deftest eof-and-malformed-stream-close-pending-and-reap-child
  (doseq [[method kind reason] [["eof" :transport :eof] ["malformed" :protocol :invalid-json]
                               ["invalid-utf8" :transport :invalid-utf8]]]
    (with-peer [conn cwd {}]
      (init! conn cwd)
      (let [pending (connection/request! conn "pending" {})
            trigger (connection/request! conn method {})
            result (deref (:done conn) 4000 ::stuck)
            frozen (connection/snapshot conn)]
        (is (= :closed (:phase result)) result)
        (is (= kind (get-in result [:close-error :kind])))
        (is (= reason (get-in result [:close-error :reason])))
        (is (= :closed (:status (deref (:reply pending) 1000 ::stuck))))
        (is (= (:close-error result) (:error (deref (:reply trigger) 1000 ::stuck))))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (integer? (:exit-code result)))
        (is (nil? (connection/close! conn)))
        (is (= (:close-error result)
               (try (connection/request! conn "late" {}) nil
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (Thread/sleep 30)
        (is (= frozen (connection/snapshot conn)))
        (when (= method "eof")
          (is (clojure.string/includes? (:stderr result) "synthetic EOF diagnostic")))))))

(deftest actual-broken-stdin-closes-write-and-reply-waiters
  (with-peer [conn cwd {"mode" "broken-stdin"}]
    (fixture/wait-ready! cwd)
    (let [req (connection/request! conn "echo" (apply str (repeat 500000 "x")))
          write (deref (:written req) 3000 ::stuck)
          reply (deref (:reply req) 1000 ::stuck)
          result (deref (:done conn) 4000 ::stuck)]
      (is (= :closed (:status write)))
      (is (true? (:attempted? write)))
      (is (= :closed (:status reply)))
      (is (= :stdin (get-in result [:close-error :reason])))
      (is (false? (fixture/fixture-alive? cwd)))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (= 0 (:pending-write-count (connection/snapshot conn)))))))

(deftest incoming-overflow-is-fatal-and-initialization-timeout-is-not-retried
  (with-peer [conn cwd {}]
    (init! conn cwd)
    (let [req (connection/request! conn "flood" {})
          result (deref (:done conn) 4000 ::stuck)]
      (is (= :capacity (get-in result [:close-error :kind])))
      (is (= :message-overflow (get-in result [:close-error :reason])))
      (is (= :closed (:status (deref (:reply req) 1000 ::stuck))))
      (is (= 64 (:queued-messages (connection/snapshot conn))))
      (is (false? (fixture/fixture-alive? cwd)))))
  (with-peer [conn cwd {"mode" "hang-init"}]
    (let [error (try (connection/initialize! conn client 150) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))
          result (deref (:done conn) 4000 ::stuck)]
      (is (= :timeout (:kind error)))
      (is (= :initialize-wait (:reason error)))
      (is (= error (:close-error result)))
      (is (= ["initialize"] (mapv #(get % "method") (seen cwd))))
      (is (false? (fixture/fixture-alive? cwd))))))

(defn wait-state! [conn predicate]
  (loop [n 0]
    (let [s (connection/snapshot conn)]
      (cond (predicate s) s
            (> n 400) (throw (ex-info "Connection state gate not reached" s))
            :else (do (Thread/sleep 5) (recur (inc n)))))))

(deftest blocked-writer-saturation-and-close-resolve-every-accepted-write
  (with-peer [conn cwd {}]
    (init! conn cwd)
    (let [pause (connection/request! conn "pause-reading" {})]
      (is (= "paused" (:result (deref (:reply pause) 2000 ::stuck)))))
    (fixture/wait-file! cwd "paused")
    (let [active (connection/request! conn "echo" (apply str (repeat 1000000 "x")))]
      (wait-state! conn #(= 1 (:attempted-write-count %)))
      (is (= ::waiting (deref (:written active) 30 ::waiting)))
      (is (= ::waiting (deref (:reply active) 30 ::waiting)))
      (let [queued (mapv #(connection/notify! conn "queued-note" {"n" %}) (range connection/write-capacity))
            full (connection/snapshot conn)
            rejected (try (connection/notify! conn "overflow-note" {}) nil
                          (catch clojure.lang.ExceptionInfo e (ex-data e)))
            rejected-request (try (connection/request! conn "overflow-request" {}) nil
                                  (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= 64 (:queued-writes full)))
        (is (= 65 (:pending-write-count full)))
        (is (= 1 (:attempted-write-count full)))
        (is (= :capacity (:kind rejected)))
        (is (= :write-overflow (:reason rejected)))
        (is (= :write-overflow (:reason rejected-request)))
        (is (= 1 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
        (let [write (deref (:written active) 1000 ::stuck)
              reply (deref (:reply active) 1000 ::stuck)
              result (deref (:done conn) 4000 ::stuck)
              frozen (connection/snapshot conn)]
          (is (= :closed (:status write)))
          (is (true? (:attempted? write)))
          (is (= :closed (:status reply)))
          (is (every? #(= {:status :closed :attempted? false :error (:close-error result)}
                         (deref % 1000 ::stuck)) queued))
          (is (= :local-close (get-in result [:close-error :reason])))
          (is (= 0 (:queued-writes frozen) (:pending-write-count frozen) (:attempted-write-count frozen)))
          (is (= 0 (get-in frozen [:rpc :pending-count])))
          (is (= ["initialize" "initialized" "pause-reading"] (mapv #(get % "method") (seen cwd))))
          (is (false? (fixture/fixture-alive? cwd)))
          (Thread/sleep 40)
          (is (= frozen (connection/snapshot conn))))))))

(deftest timed-reply-wait-is-only-a-wait-and-never-retries
  (with-peer [conn cwd {}]
    (init! conn cwd)
    (let [req (connection/request! conn "delayed-echo" {"literal" "λ\ntext"})]
      (fixture/wait-file! cwd "delayed")
      (is (= :written (:status (deref (:written req) 1000 ::stuck))))
      (is (= ::waiting (deref (:reply req) 20 ::waiting)))
      (is (= ::waiting (deref (:reply req) 20 ::waiting)))
      (is (= 1 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (= 1 (count (filter #(= "delayed-echo" (get % "method")) (seen cwd)))))
      (spit (io/file cwd "reply-release") "")
      (let [reply (deref (:reply req) 2000 ::stuck)]
        (is (= :ok (:status reply)))
        (is (= {"literal" "λ\ntext"} (:result reply)))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 1 (count (filter #(= "delayed-echo" (get % "method")) (seen cwd)))))))))

(deftest outgoing-frame-boundary-and-serialization-rejection-do-not-send
  (with-peer [conn cwd {}]
    (init! conn cwd)
    (let [id (get-in (connection/snapshot conn) [:rpc :next-id])
          base (alength (.getBytes (json/write-str {"id" id "method" "echo-size" "params" ""}) "UTF-8"))
          payload (apply str (repeat (- jsonl/frame-limit-bytes base) "x"))
          exact (connection/request! conn "echo-size" payload)]
      (is (= :written (:status (deref (:written exact) 2000 ::stuck))))
      (is (= jsonl/frame-limit-bytes (:result (deref (:reply exact) 2000 ::stuck)))))
    (let [before (count (seen cwd))
          oversized (try (connection/request! conn "echo-size" (apply str (repeat jsonl/frame-limit-bytes "x"))) nil
                         (catch clojure.lang.ExceptionInfo e (ex-data e)))
          invalid (try (connection/request! conn "echo-size" (Object.)) nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :invalid-input (:kind oversized)))
      (is (= :write-too-large (:reason oversized)))
      (is (= jsonl/frame-limit-bytes (:limit-bytes oversized)))
      (is (> (:observed-bytes oversized) (:limit-bytes oversized)))
      (is (= :serialization (:reason invalid)))
      (is (< (count (pr-str oversized)) 400))
      (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
      (is (= 0 (:pending-write-count (connection/snapshot conn))))
      (is (= :ready (:phase (connection/snapshot conn))))
      (is (= before (count (seen cwd)))))))

(deftest close-and-snapshot-remain-responsive-during-encoding
  (with-peer [conn cwd {}]
    (init! conn cwd)
    (let [entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "blocked-encoding" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (try (connection/request! conn "blocked-encoding" {}) nil
                               (catch clojure.lang.ExceptionInfo e (ex-data e))))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (map? (deref (future (connection/snapshot conn)) 500 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 500 ::stuck)))
            (deliver release true)
            (let [cause (deref task 2000 ::stuck)
                  result (deref (:done conn) 4000 ::stuck)
                  frozen (connection/snapshot conn)]
              (is (= (:close-error result) cause))
              (is (= :local-close (:reason cause)))
              (is (= 0 (:pending-write-count frozen)))
              (is (= 0 (get-in frozen [:rpc :pending-count])))
              (is (= ["initialize" "initialized"] (mapv #(get % "method") (seen cwd))))
              (is (false? (fixture/fixture-alive? cwd)))
              (Thread/sleep 30)
              (is (= frozen (connection/snapshot conn))))
            (finally (deliver release true))))))))

(deftest explicit-local-close-resolves-pending-and-freezes-terminal-state
  (with-peer [conn cwd {}]
    (init! conn cwd)
    (let [req (connection/request! conn "pending" {})]
      (is (= :written (:status (deref (:written req) 2000 ::stuck))))
      (is (true? (connection/close! conn)))
      (is (= :closed (:status (deref (:reply req) 1000 ::stuck))))
      (let [terminal (deref (:done conn) 4000 ::stuck)
            frozen (connection/snapshot conn)]
        (is (= :closed (:phase terminal)))
        (is (= :local-close (get-in terminal [:close-error :reason])))
        (is (false? (fixture/fixture-alive? cwd)))
        (is (not (contains? frozen :pending-writes)))
        (is (not (contains? frozen :stderr)))
        (Thread/sleep 30)
        (is (= frozen (connection/snapshot conn)))))))

(deftest initialization-input-and-rpc-errors-do-not-send-initialized
  (with-peer [conn cwd {}]
    (doseq [[params timeout] [[{} 1000] [client 0] [client nil]]]
      (is (= :invalid-input (:kind (try (connection/initialize! conn params timeout) nil
                                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
    (is (= :open (:phase (connection/snapshot conn))))
    (is (not (.exists (io/file cwd "seen.jsonl")))))
  (with-peer [conn cwd {"mode" "init-error"}]
    (let [error (try (connection/initialize! conn client 2000) nil
                     (catch clojure.lang.ExceptionInfo e (ex-data e)))
          result (deref (:done conn) 4000 ::stuck)]
      (is (= :rpc (:kind error)))
      (is (= -32600 (get-in error [:rpc-error "code"])))
      (is (contains? (:rpc-error error) "data"))
      (is (= error (:close-error result)))
      (is (= ["initialize"] (mapv #(get % "method") (seen cwd))))
      (is (false? (fixture/fixture-alive? cwd))))))
