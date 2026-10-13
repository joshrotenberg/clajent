(ns lab.clajent-project-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [lab.clajent-project :as live]))

(def input (delay (live/capture live/source-root)))
(defn report [] {"revision" (:revision @input) "summary" "Use the existing asynchronous turn API."
                "done" ["Asynchronous turns already exist."] "next" ["Test one real outcome."]
                "blockers" [] "decisions" []
                "evidence" [{"file" "src/clajent/core.clj" "line" 13 "note" "start! returns a handle."}]})
(defn completed [] {:status :completed :provider :claude :data (report) :duration-ms 30
                   :session {:provider :claude :id "fixture-session"}
                   :native {:observer {:overflow-count 0 :abandoned-count 0}}})
(defn fixture []
  (let [calls (atom []) callbacks (atom {}) handles (atom {}) cancels (atom [])
        rt (live/runtime {:start (fn [request options]
                                   (let [id (name (:provider request)) h (promise)]
                                     (swap! calls conj request)
                                     (swap! callbacks assoc id (:on-event options))
                                     (swap! handles assoc id h) h))
                          :cancel (fn [h] (swap! cancels conj h) true)})]
    {:rt rt :calls calls :callbacks callbacks :handles handles :cancels cancels}))
(defn await-phase [rt id phase]
  (loop [n 100]
    (if (or (= phase (:run-phase (live/item @(:state rt) id))) (zero? n))
      (= phase (:run-phase (live/item @(:state rt) id)))
      (do (Thread/sleep 10) (recur (dec n))))))
(defn finish-all! [handles]
  (doseq [[_ h] @handles] (deliver h {:status :cancelled :error {:message "Fixture cleanup"}})))

(deftest report-contract-checks-real-bounds
  (is (nil? (live/check-report @input (report))))
  (doseq [value [(assoc (report) "revision" "different")
                 (assoc (report) "extra" true)
                 (assoc-in (report) ["evidence" 0 "line"] 0)
                 (assoc-in (report) ["evidence" 0 "file"] "outside")
                 (assoc (report) "next" ["1" "2" "3" "4"])
                 (assoc (report) "blockers" [{"text" "x" "needs_user" "yes"}])]]
    (is (some? (live/check-report @input value)))))

(deftest concurrent-starts-launch-exactly-one-pair
  (let [{:keys [rt calls handles]} (fixture)
        replies (mapv deref [(future (live/command! rt {:action :start-live}))
                            (future (live/command! rt {:action :start-live}))])]
    (is (= 1 (count (filter :ok replies))))
    (is (= #{:claude :codex} (set (map :provider @calls))))
    (is (= 2 (count @calls)))
    (is (= :in-progress (:status (live/item @(:state rt) "claude"))))
    (finish-all! handles)))

(deftest terminal-events-are-not-terminal-results
  (let [{:keys [rt callbacks handles]} (fixture)]
    (live/start-project! rt)
    ((get @callbacks "claude") {:type :run-state :data {:state :completed}})
    (is (= :running (:run-phase (live/item @(:state rt) "claude"))))
    (is (= :in-progress (:status (live/item @(:state rt) "claude"))))
    (deliver (get @handles "claude") (completed))
    (is (await-phase rt "claude" :completed))
    (is (= :done (:status (live/item @(:state rt) "claude"))))
    (is (= :running (:run-phase (live/item @(:state rt) "codex"))))
    (is (= :running (:run-phase (live/project @(:state rt)))))
    (deliver (get @handles "codex") {:status :failed :error {:message "Invented provider failure"}})
    (is (await-phase rt "codex" :failed))
    (is (= :finished (:run-phase (live/project @(:state rt)))))
    (is (:needs-user? (live/item @(:state rt) "codex")))
    (is (= 1 (count (filter :proposal? (:items (live/project @(:state rt)))))))))

(deftest invalid-output-becomes-attention-not-success
  (let [{:keys [rt handles]} (fixture)]
    (live/start-project! rt)
    (deliver (get @handles "claude") (assoc (completed) :data (assoc (report) "revision" "wrong")))
    (is (await-phase rt "claude" :invalid-report))
    (is (= :blocked (:status (live/item @(:state rt) "claude"))))
    (is (empty? (filter :proposal? (:items (live/project @(:state rt))))))
    (finish-all! handles)))

(deftest cancellation-is-explicit-and-one-provider-only
  (let [{:keys [rt handles cancels]} (fixture)]
    (live/start-project! rt)
    (is (:ok (live/command! rt {:action :cancel-live :item-id "claude"})))
    (is (= [(get @handles "claude")] @cancels))
    (is (= :stopping (:run-phase (live/item @(:state rt) "claude"))))
    (is (= :running (:run-phase (live/item @(:state rt) "codex"))))
    (deliver (get @handles "claude") {:status :cancelled :error {:message "Cancelled"}})
    (is (await-phase rt "claude" :cancelled))
    (finish-all! handles)))

(deftest late-events-and-raw-content-do-not-overwrite-result
  (let [{:keys [rt handles callbacks]} (fixture)]
    (live/start-project! rt)
    ((get @callbacks "claude") {:type :message :data {:text "PRIVATE NARRATION"} :native {"thinking" "RAW"}})
    (is (not (.contains (pr-str @(:state rt)) "PRIVATE NARRATION")))
    (is (not (.contains (pr-str @(:state rt)) "RAW")))
    (deliver (get @handles "claude") (completed))
    (is (await-phase rt "claude" :completed))
    (let [before (live/item @(:state rt) "claude")]
      ((get @callbacks "claude") {:type :message :data {:text "late"}})
      (is (= before (live/item @(:state rt) "claude"))))
    (finish-all! handles)))

(deftest restart-preserves-completed-work-and-marks-unknown-turns
  (let [{:keys [rt handles]} (fixture)]
    (live/start-project! rt)
    (deliver (get @handles "claude") (completed))
    (is (await-phase rt "claude" :completed))
    (let [recovered (live/recover @(:state rt))]
      (is (= :completed (:run-phase (live/item recovered "claude"))))
      (is (= :interrupted (:run-phase (live/item recovered "codex"))))
      (is (:needs-user? (live/item recovered "codex")))
      (is (= :interrupted (:run-phase (live/project recovered)))))
    (finish-all! handles)))

(deftest local-notes-and-rejected-simulation-never-launch
  (let [{:keys [rt calls]} (fixture)]
    (is (:ok (live/command! rt {:action :message :scope "clajent" :text "Keep scope small"})))
    (is (= "Note saved locally. It has not been sent to a running agent."
           (:text (last (get-in @(:state rt) [:messages "clajent"])))))
    (doseq [action [:reset :advance :decide :unblock]]
      (is (false? (:ok (live/command! rt {:action action :project-id "clajent"})))))
    (is (empty? @calls))))

(deftest storage-failure-does-not-hide-terminal-facts
  (let [{:keys [rt handles]} (fixture)]
    (live/start-project! rt)
    (with-redefs [live/save! (fn [& _] (throw (ex-info "Disk full (synthetic)" {})))]
      (deliver (get @handles "claude") (completed))
      (is (await-phase rt "claude" :completed))
      (is (= "Disk full (synthetic)" (:storage-error @(:state rt)))))
    (finish-all! handles)))

(deftest durable-state-is-private-and-survives-reload
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "dashboard-test-" (make-array java.nio.file.attribute.FileAttribute 0)))
        path (str dir "/state.edn")
        rt (live/runtime {:state-file path})]
    (try
      (is (:ok (live/command! rt {:action :message :scope "clajent" :text "Persistent note"})))
      (is (= @(:state rt) @(:state (live/runtime {:state-file path}))))
      (is (= "rw-------" (java.nio.file.attribute.PosixFilePermissions/toString
                           (java.nio.file.Files/getPosixFilePermissions (.toPath (io/file path)) (make-array java.nio.file.LinkOption 0)))))
      (finally (.delete (io/file path)) (.delete dir)))))

(deftest start-storage-failure-launches-nothing-and-stays-ready
  (let [{:keys [rt calls]} (fixture)
        saves (atom 0)
        rt (assoc rt :state-file "/invented/synthetic/state.edn")]
    (with-redefs [live/save! (fn [& _] (when (= 2 (swap! saves inc)) (throw (ex-info "Synthetic start write failure" {}))))]
      (is (false? (:ok (live/command! rt {:action :start-live})))))
    (is (empty? @calls))
    (is (= :ready (:run-phase (live/project @(:state rt)))))
    (is (every? #(= :ready (:run-phase %)) (:items (live/project @(:state rt)))))))

(deftest bad-terminal-shape-becomes-visible-failure
  (let [{:keys [rt handles]} (fixture)]
    (live/start-project! rt)
    (deliver (get @handles "claude") nil)
    (is (await-phase rt "claude" :failed))
    (is (= :blocked (:status (live/item @(:state rt) "claude"))))
    (is (false? (:ok (live/command! rt {:action :cancel-live :item-id "claude"}))))
    (finish-all! handles)))

(deftest completed-report-round-trips-and-keeps-observed-session-on-failure
  (let [{:keys [rt handles callbacks]} (fixture)]
    (live/start-project! rt)
    ((get @callbacks "codex") {:type :run-state :data {:state :running :session-id "fixture-observed-session"}})
    (deliver (get @handles "claude") (completed))
    (deliver (get @handles "codex") {:status :failed :error {:message "Synthetic failure"}})
    (is (await-phase rt "claude" :completed))
    (is (await-phase rt "codex" :failed))
    (is (= "fixture-observed-session" (get-in (live/item @(:state rt) "codex") [:session :id])))
    (is (= @(:state rt) (edn/read-string (pr-str @(:state rt)))))
    (is (= @(:state rt) (live/recover @(:state rt))))))
