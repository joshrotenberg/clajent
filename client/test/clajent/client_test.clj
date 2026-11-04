(ns clajent.client-test
  (:require
   [clajent.client :as a]
   [clajent.kernel.events :as events]
   [clajent.kernel.rpc :as rpc]
   [clajent.kernel.test-support :as ts]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing use-fixtures]])
  (:import
   (java.net ServerSocket)))

(def ^:dynamic *port* nil)

(defn with-server [f]
  (let [^ServerSocket ss (rpc/start! 0)]
    (try (binding [*port* (.getLocalPort ss)] (f))
         (finally (.close ss)))))

(use-fixtures :each ts/with-kernel with-server)

(defn- live [& opts]
  (let [c (apply a/connect opts)]
    (is (a/await-live c 5000))
    c))

(defn- caught-up? [c] (= (events/current-seq) (:seq (a/state c))))

(deftest replicas-match-the-kernel-over-both-transports
  (doseq [c [(live :kernel :local) (live :port *port*) (live :port *port* :codec :transit)]]
    (events/publish! {:event :session/created :session/id (str "s-" (rand-int 1000000))
                      :session {:provider :claude :cwd "/w" :title "t"}})
    (is (ts/wait-until #(caught-up? c)))
    (is (= (events/view) (a/view c)))
    (a/disconnect c)))

(deftest reconnect-resumes-after-the-last-seen-event
  (let [c (live :port *port*)
        seen (atom [])]
    (a/watch! c :t (fn [e _] (swap! seen conj (:event e))))
    ((:close @(:conn c)))
    (events/publish! {:event :test/while-away})
    (is (ts/wait-until #(and (= :live (a/status c)) (caught-up? c)) :timeout-ms 8000))
    (is (= [:client/disconnected :client/connected :test/while-away] (take-last 3 @seen)))
    (is (= (events/view) (a/view c)))
    (a/disconnect c)))

(deftest errors-carry-the-kernel-code
  (let [c (live :kernel :local)]
    (is (= :not-found (try (a/prompt! c "nope" "x") nil
                           (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
    (a/disconnect c)))

(deftest await-turn-answers-finished-turns-from-the-cache
  (let [c (live :port *port*)
        id (:session/id (a/create! c {:provider :claude :cwd (ts/double-dir {:managed true :turn_cases [{:text "FOUR"}]})
                                      :binary ts/claude-double}))]
    (is (a/await-session c id #(= :idle (:status %)) 5000))
    (let [{turn-id :turn/id} (a/prompt! c id "2+2?")]
      (is (ts/wait-until #(get @(:turns c) turn-id)))
      (is (= "FOUR" (:answer (a/await-turn c turn-id 10)))))
    (is (= :pending (:status (a/await-turn c "t-never" 50))))
    (a/disconnect c)))

(deftest scopes-run-turns-check-and-clean-up
  (let [dir (ts/double-dir {:managed true :turn_cases [{:text "FIXED"} {:text "REVISED"}]})
        counter (io/file dir "count")
        verify {:program "bash" :args ["-c" (str "n=$(cat " counter " 2>/dev/null || echo 0); echo $((n+1)) > " counter "; [ $n -ge 1 ]")]}
        ids (atom nil)
        result (a/with-scope [scope {:port *port*}]
                 (let [w (a/open! scope {:provider :claude :cwd dir :binary ts/claude-double})]
                   (reset! ids @(:sessions scope))
                   (loop [attempt 1 prompt "fix it"]
                     (let [t (a/turn! w prompt :timeout-ms 10000)
                           check (a/exec scope verify)]
                       (if (= :succeeded (:status check))
                         {:attempt attempt :text (:text t)}
                         (recur (inc attempt) "revise"))))))]
    (is (= {:attempt 2 :text "REVISED"} result))
    (testing "the scope closed what it opened"
      (is (ts/wait-until #(every? (fn [id] (= :closed (:status (ts/session id)))) @ids))))))

(deftest scope-approvals-default-to-deny-and-are-attributed
  (let [dir (ts/double-dir {:managed true :turn_cases [{:mode "controlled" :permissions [{:id "ask-1" :input {:file_path "a.txt"}}]}]})]
    (future (Thread/sleep 1500) (spit (io/file dir "finish-turn") ""))
    (a/with-scope [scope {:kernel :local}]
      (let [w (a/open! scope {:provider :claude :cwd dir :binary ts/claude-double})]
        (is (= :completed (:status (a/turn! w "tidy" :timeout-ms 10000))))))
    (let [decided (filter #(= "ask-1" (:request-id %)) (ts/events-of :kinds #{:session/approval-decided}))]
      (is (= [[:deny "script"]] (map (juxt :decision :by) decided))))))

(deftest a-scope-closes-sessions-even-when-the-body-throws
  (let [ids (atom nil)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                          (a/with-scope [scope {:port *port*}]
                            (a/open! scope {:provider :claude :cwd (ts/double-dir {:managed true}) :binary ts/claude-double})
                            (reset! ids @(:sessions scope))
                            (throw (ex-info "boom" {})))))
    (is (ts/wait-until #(every? (fn [id] (= :closed (:status (ts/session id)))) @ids)))))

(deftest turn-timeouts-and-exec-outcomes
  (let [dir (ts/double-dir {:managed true :turn_cases [{:mode "controlled"}] :control_cases [{:complete_after_ack true}]})]
    (a/with-scope [scope {:port *port*}]
      (let [w (a/open! scope {:provider :claude :cwd dir :binary ts/claude-double})]
        (is (= :timeout (:status (a/turn! w "long" :timeout-ms 400)))))
      (is (= :failed (:status (a/exec scope {:program "false"}))))
      (is (= :timeout (:status (a/exec scope {:program "sleep" :args ["5"] :timeout-ms 200}))))
      (is (= :error (:status (a/exec scope {:program "/no/such/program"}))))
      (a/cancel! scope)
      (is (= :cancelled (:status (a/exec scope {:program "true"})))))))

(deftest long-waits-are-not-cut-off-by-the-client
  (let [c (live :port *port*)]
    (events/publish! {:event :test/ping})
    (clajent.kernel.registry/register! :test/slow {:kind :command :params [:timeout-ms]
                                                 :handler (fn [{:keys [timeout-ms]} _] (Thread/sleep timeout-ms) :done)})
    (is (= :done (a/call c :test/slow {:timeout-ms 11000})))
    (a/disconnect c)))
