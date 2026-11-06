(ns clajent.codex-queue-list-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [clojure.data.json :as json]
            [clajent.internal.codex-queue :as queue]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clajent.internal.codex-connection :as connection]
            [clajent.codex-connection-test :as peer]
            [clajent.codex-queue-test :as support]
            [clajent.process-test :as fixture]))

(def uuid "019b1e96-6935-7a02-a61e-325504b0b832")
(def row {"id" "opaque-queue-id" "clientUserMessageId" "caller"
          "input" [{"type" "skill" "name" "fixture" "path" "/fixture/skill"}]
          "extra" {"preserved" true}})
(defn calls [cwd] (filterv #(= "thread/queue/list" (get % "method")) (peer/seen cwd)))

(deftest nullable-pagination-omission-and-uint32-boundaries
  (is (= {"threadId" uuid} (queue/list-params uuid {})))
  (is (= {"threadId" uuid "cursor" nil "limit" nil}
         (queue/list-params uuid {:cursor nil :limit nil})))
  (doseq [limit [0 1 4294967295]]
    (is (= limit (get (queue/list-params uuid {:limit limit}) "limit"))))
  (doseq [cursor ["" "  opaque λ\n$(literal)  "]]
    (is (= cursor (get (queue/list-params uuid {:cursor cursor}) "cursor"))))
  (doseq [options [nil [] {:cursor 1} {:cursor :id} {:cursor "bad\u0000id"}
                   {:limit -1} {:limit 4294967296} {:limit 1.0} {:limit true}
                   {:limit "10"} {:unexpected true} {"cursor" "bad-key"}]]
    (is (= :invalid-input (:kind (support/cause #(queue/list-params uuid options))))))
  (is (= :thread-id (:reason (support/cause #(queue/list-params "named" {}))))))

(deftest listing-during-a-turn-keeps-hints-and-completion-separate
  (peer/with-peer [conn cwd {"turn_cases" [{"mode" "controlled"}]}]
    (let [ref (support/create! conn cwd) op (turn/start! conn ref "active")]
      (is (= :started (:status (deref (:started op) 2000 ::stuck))))
      (let [receipt (deref (:result (queue/add! conn ref "m" "queued text")) 2000 ::stuck)
            listing (queue/list! conn ref) r (deref (:result listing) 2000 ::stuck)]
        (is (= :queued (:status receipt)))
        (is (= :written (:status @(:written listing))))
        (is (= :ok (:status @(:reply listing))))
        (is (= :listed (:status r)))
        (is (= ref (:thread r)))
        (is (= [(:submission-id receipt)] (mapv #(get % "id") (:submissions r))))
        (is (= "queued text" (get-in r [:submissions 0 "input" 0 "text"])))
        (is (= {"kept" true} (get-in r [:submissions 0 "extra"])))
        (is (= {"kept" true} (get-in r [:native "result" "extra"])))
        (is (contains? r :next-cursor))
        (is (nil? (:next-cursor r)))
        (is (= {"threadId" (:id ref)} (get (first (calls cwd)) "params")))
        (is (= ::waiting (deref (:result op) 30 ::waiting)))
        (let [hints (loop [out []]
                      (if-let [frame (turn/next-message! op 30)]
                        (recur (cond-> out (= "thread/queue/changed" (:method frame)) (conj frame))) out))]
          (is (= 3 (count hints)))
          (is (= #{uuid "019b1e96-6935-7a02-a61e-325504b0b833"}
                 (set (map #(get-in % [:params "threadId"]) hints)))))
        (is (= r @(:result listing)))
        (is (= 1 (count (calls cwd))))
        (is (= 1 (count (filter #(= "turn/start" (get % "method")) (peer/seen cwd))))))
      @(-> (connection/request! conn "fixture/complete" {}) :reply)
      (is (= :completed (:status (deref (:result op) 2000 ::stuck)))))))

(deftest explicit-pages-preserve-opaque-cursors-raw-input-and-absence
  (peer/with-peer [conn cwd {"queue_list_cases"
                            [{"reply" {"data" [row row] "nextCursor" " opaque λ "}}
                             {"reply" {"data" []}}]}]
    (let [ref (support/create! conn cwd)
          first-page (deref (:result (queue/list! conn ref {:limit 0 :cursor nil})) 2000 ::stuck)]
      (is (= :listed (:status first-page)))
      (is (= [row row] (:submissions first-page)))
      (is (= " opaque λ " (:next-cursor first-page)))
      (is (= 1 (count (calls cwd))))
      (let [second-page (deref (:result (queue/list! conn ref {:cursor (:next-cursor first-page)
                                                            :limit 4294967295})) 2000 ::stuck)]
        (is (= :listed (:status second-page)))
        (is (= [] (:submissions second-page)))
        (is (not (contains? second-page :next-cursor)))
        (is (= 2 (count (calls cwd))))
        (is (= [{"threadId" uuid "limit" 0 "cursor" nil}
                {"threadId" uuid "limit" 4294967295 "cursor" " opaque λ "}]
               (mapv #(get % "params") (calls cwd)))))))
  (peer/with-peer [conn cwd {"queue_list_cases" [{"reply" {"data" [] "nextCursor" ""}}]}]
    (let [ref (support/create! conn cwd) r @(-> (queue/list! conn ref) :result)]
      (is (= "" (:next-cursor r)))
      (is (= :listed (:status r))))))

(deftest malformed-selected-fields-and-rpc-errors-do-not-close-the-endpoint
  (doseq [case [{"reply" {}} {"reply" {"data" nil}} {"reply" {"data" {}}}
                {"reply" {"data" [nil]}} {"reply" {"data" [(dissoc row "id")]}}
                {"reply" {"data" [(assoc row "id" " ")]}}
                {"reply" {"data" [(assoc row "clientUserMessageId" nil)]}}
                {"reply" {"data" [(assoc row "input" {})]}}
                {"reply" {"data" [] "nextCursor" 42}} {"mode" "rpc-error"}]]
    (peer/with-peer [conn cwd {"queue_list_cases" [case]}]
      (let [ref (support/create! conn cwd) r @(-> (queue/list! conn ref) :result)]
        (is (= :failed (:status r)))
        (is (= (if (= "rpc-error" (get case "mode")) :rpc :protocol) (get-in r [:error :kind])))
        (is (not (contains? r :submissions)))
        (is (some? (:native r)))
        (when (= "rpc-error" (get case "mode"))
          (is (= -32001 (get-in r [:error :rpc-error "code"])))
          (is (= {"kept" true} (get-in r [:error :rpc-error "data"]))))
        (is (= :ready (:phase (connection/snapshot conn))))
        (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
        (is (= 1 (count (calls cwd))))))))

(deftest opt-in-and-endpoint-guards-apply-before-registration
  (peer/with-peer [conn cwd {}]
    (peer/init! conn cwd)
    (let [ref (:thread @(-> (thread/start! conn {}) :result))
          before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :experimental-api-required (:reason (support/cause #(queue/list! conn ref)))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (is (empty? (calls cwd)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) before (get-in (connection/snapshot conn) [:rpc :next-id])]
      (is (= :cursor (:reason (support/cause #(queue/list! conn ref {:cursor true})))))
      (is (= :wrong-connection
             (:reason (support/cause #(queue/list! conn (assoc ref :connection-id "foreign"))))))
      (is (= before (get-in (connection/snapshot conn) [:rpc :next-id])))
      (connection/close! conn)
      (is (= :connection-not-ready (:reason (support/cause #(queue/list! conn ref)))))
      (is (empty? (calls cwd))))))

(deftest explicit-waits-eof-and-close-during-encoding
  (peer/with-peer [conn cwd {"queue_list_cases" [{"mode" "delayed"}]}]
    (let [ref (support/create! conn cwd) listing (queue/list! conn ref)]
      (fixture/wait-file! cwd "queue-list-waiting")
      (is (= :written (:status (deref (:written listing) 1000 ::stuck))))
      (dotimes [_ 2] (is (= ::waiting (deref (:result listing) 20 ::waiting))))
      (is (= 1 (count (calls cwd))))
      (spit (io/file cwd "queue-list-release") "")
      (is (= :listed (:status (deref (:result listing) 2000 ::stuck))))
      (is (= 1 (count (calls cwd))))))
  (peer/with-peer [conn cwd {"queue_list_cases" [{"mode" "eof"}]}]
    (let [ref (support/create! conn cwd) r (deref (:result (queue/list! conn ref)) 2000 ::stuck)]
      (is (= :closed (:status r)))
      (is (= ref (:thread r)))
      (is (= :eof (get-in r [:error :reason])))
      (is (not (contains? r :submissions)))))
  (peer/with-peer [conn cwd {}]
    (let [ref (support/create! conn cwd) entered (promise) release (promise) original json/write-str]
      (with-redefs [json/write-str (fn [value & args]
                                    (when (= "thread/queue/list" (get value "method"))
                                      (deliver entered true) @release)
                                    (apply original value args))]
        (let [task (future (support/cause #(queue/list! conn ref)))]
          (try
            (is (= true (deref entered 1000 ::stuck)))
            (is (= true (deref (future (connection/close! conn)) 1000 ::stuck)))
            (deliver release true)
            (is (= :local-close (:reason (deref task 2000 ::stuck))))
            (is (= 0 (get-in (connection/snapshot conn) [:rpc :pending-count])))
            (is (empty? (calls cwd)))
            (finally (deliver release true))))))))
