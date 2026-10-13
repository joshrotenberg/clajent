(ns lab.context-snapshot-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [lab.context-snapshot :as snapshot]
            [lab.project-context :as pc]
            [lab.project-lead :as lead]
            [lab.project-lead-test :as fixture]
            [lab.clajent-project :as live]))

(deftest snapshots-recover-exact-unicode-and-never-overwrite
  (let [dir (fixture/tmp) ctx (lead/context {:projects [(lead/new-project)] :messages {lead/id [{:role :user :text "Résumé 🌿"}]}})
        ref (snapshot/save! (.getPath dir) "cycle" 1000 ctx)
        second-ref (snapshot/save! (.getPath dir) "cycle" 1001 (assoc ctx :project-notes ["Changed"]))]
    (is (= (pc/serialize ctx) (snapshot/read-text ref)))
    (is (= (pc/byte-size ctx) (:bytes ref)))
    (is (= :constructed (:provenance ref)))
    (is (not= (:path ref) (:path second-ref)))
    (is (= ctx (edn/read-string (snapshot/read-text ref))))
    (is (= #{java.nio.file.attribute.PosixFilePermission/OWNER_READ}
           (set (java.nio.file.Files/getPosixFilePermissions (.toPath (io/file (:path ref))) (make-array java.nio.file.LinkOption 0)))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match"
          (snapshot/read-text (assoc ref :sha256 "wrong"))))
    (doseq [field [:version :scope :provenance]]
      (is (thrown? clojure.lang.ExceptionInfo (snapshot/read-text (assoc ref field :wrong)))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"snapshot byte limit"
          (snapshot/save! (.getPath dir) "cycle" 1002 {:too-large (apply str (repeat 30000 "x"))})))
    ;; Alter the file itself, not the metadata: both excess and truncated bodies fail.
    (java.nio.file.Files/setPosixFilePermissions (.toPath (io/file (:path ref)))
      (java.nio.file.attribute.PosixFilePermissions/fromString "rw-------"))
    (spit (:path ref) "extra" :append true :encoding "UTF-8")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match" (snapshot/read-text ref)))
    (spit (:path ref) "short" :encoding "UTF-8")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not match" (snapshot/read-text ref))))
  (is (thrown? clojure.lang.ExceptionInfo (snapshot/read-text {:version 1 :scope :project-context :provenance :constructed :bytes 999999}))))

(deftest cycle-turns-share-constructed-context-despite-new-notes-and-restart
  (let [{:keys [rt calls]} (fixture/fixture)
        expected (pc/serialize (lead/context @(:state rt)))]
    (lead/wake! rt)
    (fixture/wait-calls calls 1)
    (let [ref (:context-snapshot (lead/lead rt))]
      (is (= expected (snapshot/read-text ref)))
      (is (= ref (:context-snapshot (first (:turns (lead/project @(:state rt)))))))
      (is (= ref (get-in (lead/project (edn/read-string (slurp (:state-file rt)))) [:lead :context-snapshot])))
      (lead/command! rt {:action :message :scope lead/id :text "This note belongs to a later cycle."})
      (deliver (:handle (first @calls)) (fixture/complete fixture/plan))
      (fixture/wait-calls calls 3)
      (fixture/resolve-workers! calls)
      (fixture/wait-calls calls 4)
      (is (every? #(.contains ^String (get-in % [:request :prompt]) expected) @calls))
      (is (not (.contains (snapshot/read-text ref) "This note belongs")))
      (deliver (:handle (nth @calls 3)) (fixture/complete fixture/review))
      (is (fixture/until #(not (:active? (lead/lead rt)))))
      (let [turns (:turns (lead/project @(:state rt)))
            restarted (lead/runtime {:state-file (:state-file rt) :artifact-dir (:artifact-dir rt)
                                     :start (fn [& _] (throw (Exception. "No replay")))})]
        (is (= 4 (count turns)))
        (is (every? #(and (= ref (:context-snapshot %)) (= (:cycle-id ref) (:cycle-id %))) turns))
        (is (= expected (snapshot/read-text (:context-snapshot (first (:turns (lead/project @(:state restarted))))))))
        (is (= 4 (count @calls))))
      (lead/command! rt {:action :add-lead-task :title "Next document" :acceptance "A short complete guide."})
      (lead/wake! rt)
      (fixture/wait-calls calls 5)
      (let [next-ref (:context-snapshot (lead/lead rt))
            turns (:turns (lead/project @(:state rt)))]
        (is (not= (:cycle-id ref) (:cycle-id next-ref)))
        (is (not= (:path ref) (:path next-ref)))
        (is (= ref (:context-snapshot (first turns))))
        (is (= next-ref (:context-snapshot (last turns))))
        (is (.contains (snapshot/read-text next-ref) "This note belongs")))
      (lead/pause! rt)
      (deliver (:handle (nth @calls 4)) {:status :failed :error {:message "Synthetic stop"}})
      (is (fixture/until #(not (:active? (lead/lead rt))))))))

(deftest snapshot-write-or-reference-save-failure-starts-no-provider
  (let [{:keys [rt calls]} (fixture/fixture)]
    (with-redefs [snapshot/save! (fn [& _] (throw (ex-info "Synthetic snapshot failure" {})))]
      (lead/wake! rt)
      (is (fixture/until #(not (:active? (lead/lead rt)))))
      (is (empty? @calls))
      (is (empty? (:turns (lead/project @(:state rt)))))
      (is (nil? (:context-snapshot (lead/lead rt))))
      (is (= :attention (:phase (lead/lead rt))))))
  (let [{:keys [rt calls]} (fixture/fixture)
        save live/save!]
    (with-redefs [live/save! (fn [path state]
                             (if (get-in (lead/project state) [:lead :context-snapshot])
                               (throw (ex-info "Synthetic reference save failure" {}))
                               (save path state)))]
      (lead/wake! rt)
      (is (fixture/until #(not (:active? (lead/lead rt)))))
      (is (empty? @calls))
      (is (:storage-error @(:state rt)))
      (is (empty? (:turns (lead/project @(:state rt)))))
      (is (nil? (get-in (lead/project (edn/read-string (slurp (:state-file rt)))) [:lead :context-snapshot]))))))

(deftest legacy-turns-remain-without-invented-context
  (let [{:keys [rt calls]} (fixture/fixture)
        old-turn {:id "old" :kind :lead :provider :claude :status :completed}]
    (lead/put! rt lead/change assoc :turns [old-turn])
    (let [restarted (lead/runtime {:state-file (:state-file rt) :artifact-dir (:artifact-dir rt)})]
      (is (= [old-turn] (:turns (lead/project @(:state restarted)))))
      (is (empty? @calls)))
    (lead/put! rt (fn [s] (-> s
                             (lead/change assoc :turns [(assoc old-turn :status :running)])
                             (lead/change assoc-in [:lead :active?] true))))
    (let [restarted (lead/runtime {:state-file (:state-file rt) :artifact-dir (:artifact-dir rt)})
          turn (first (:turns (lead/project @(:state restarted))))]
      (is (= :interrupted (:status turn)))
      (is (not (contains? turn :context-snapshot))))))
