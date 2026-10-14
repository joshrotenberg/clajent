(ns lab.code-runtime-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [lab.code-candidate-test :as fixture]
            [lab.code-runtime :as runtime]
            [lab.clajent-project :as storage]))

(defn submit [id] {:action :code-submit :id id :title "A small code task"
                   :acceptance "A specific verified result" :provider :codex :area :dashboard})
(defn options [repo dir]
  {:repository (str repo) :home (str dir "-home") :start (fn [& _] (throw (ex-info "No provider expected" {})))})

(deftest admission-is-serialized-idempotent-and-pins-server-input
  (fixture/fixture
    (fn [{:keys [repo dir base]}]
      (let [begun (promise) release (promise) seen (atom [])
            execute (fn [task {:keys [directory on-state]}]
                      (swap! seen conj task) (deliver begun true) @release
                      (let [state {:status :ready :task task :execution-mode :injected}]
                        (storage/save! (str (io/file directory "work.edn")) state)
                        (on-state state) state))
            rt (runtime/runtime (assoc (options repo dir) :execute execute)) id (str (random-uuid))]
        (is (:ok (runtime/command! rt (submit id))))
        (is (deref begun 5000 false))
        (let [job @(:job rt)]
          (is (:duplicate? (runtime/command! rt (submit id))))
          (is (false? (:ok (runtime/command! rt (submit (str (random-uuid)))))))
          (is (= 1 (count @seen)))
          (is (= base (:base (first @seen))))
          (is (= (.getCanonicalPath repo) (:repository (first @seen))))
          (is (= [:dashboard/test :dashboard/build] (:checks (first @seen))))
          (deliver release true) (is (deref job 5000 false)))
        (is (get-in @(:state rt) [:current :can-accept?]))
        (let [reloaded (runtime/runtime (options repo dir))]
          (is (= :ready (get-in @(:state reloaded) [:current :status])))
          (is (false? (:busy? @(:state reloaded))))
          (is (:duplicate? (runtime/command! reloaded (submit id)))))))))

(deftest disabled-mode-and-client-overrides-never-admit-work
  (fixture/fixture
    (fn [{:keys [repo dir]}]
      (let [home (str dir "-disabled") rt (runtime/runtime {:repository (str repo) :home home})]
        (is (= :disabled (:mode @(:state rt))))
        (is (false? (:ok (runtime/command! rt (submit (str (random-uuid)))))))
        (is (not (.exists (io/file home)))))
      (let [rt (runtime/runtime (options repo dir))]
        (doseq [command [(assoc (submit (str (random-uuid))) :repository "/elsewhere")
                         (assoc (submit (str (random-uuid))) :checks [:arbitrary/shell])
                         (assoc (submit (str (random-uuid))) :id "../../outside")
                         (assoc (submit (str (random-uuid))) :area :unknown)]]
          (is (false? (:ok (runtime/command! rt command)))))
        (is (not (.exists (io/file (:home rt)))))))))

(deftest stale-decision-ids-and-unsettled-handles-block-mutation
  (fixture/fixture
    (fn [{:keys [repo dir]}]
      (let [owned (Object.) calls (atom 0)
            rt (runtime/runtime
                 (assoc (options repo dir)
                        :execute (fn [task {:keys [handle]}] (reset! handle owned)
                                   {:status :interrupted :task task :owned-turn-unsettled? true})
                        :cancel (fn [h] (is (identical? owned h)) (swap! calls inc))))
            id (str (random-uuid))]
        (is (:ok (runtime/command! rt (submit id))))
        (when-let [job @(:job rt)] (is (deref job 5000 false)))
        (is (:busy? @(:state rt)))
        (is (false? (:ok (runtime/command! rt {:action :code-accept :id id}))))
        (is (false? (:ok (runtime/command! rt {:action :code-stop :id (str (random-uuid))}))))
        (is (:ok (runtime/command! rt {:action :code-stop :id id})))
        (is (= 1 @calls))
        (is (false? (:ok (runtime/command! rt (submit (str (random-uuid)))))))))))

(deftest missing-work-after-persisted-admission-recovers-unknown
  (fixture/fixture
    (fn [{:keys [repo dir]}]
      (let [opts (options repo dir) id (str (random-uuid))]
        (storage/save! (str (io/file (:home opts) "current.edn")) {:id id :title "Admitted before crash"})
        (let [rt (runtime/runtime opts)]
          (is (= :interrupted (get-in @(:state rt) [:current :status])))
          (is (false? (:can-submit? @(:state rt))))
          (is (= id (get-in @(:state rt) [:current :id])))
          (is (= "Admitted before crash" (get-in @(:state rt) [:current :title])))
          (is (= (.getCanonicalPath (io/file (:home opts) id)) (get-in @(:state rt) [:current :directory])))
          (is (:duplicate? (runtime/command! rt (submit id)))))))))

(deftest repeated-completed-decisions-acknowledge-without-repeating-effects
  (fixture/fixture
    (fn [{:keys [repo dir]}]
      (doseq [[action status] [[:code-accept :accepted] [:code-reject :rejected]]]
        (let [opts (options repo (str dir (name status))) id (str (random-uuid)) calls (atom 0)]
          (storage/save! (str (io/file (:home opts) "current.edn")) {:id id :title "Ready"})
          (storage/save! (str (io/file (:home opts) id "work.edn")) {:status :ready})
          (let [rt (runtime/runtime (assoc opts :decide (fn [& _] (swap! calls inc) {:status status})))]
            (is (:ok (runtime/command! rt {:action action :id id})))
            (is (:ok (runtime/command! rt {:action action :id id})))
            (is (= 1 @calls))
            (is (= status (get-in @(:state rt) [:current :status])))))))))
