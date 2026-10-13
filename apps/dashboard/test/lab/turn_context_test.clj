(ns lab.turn-context-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.java.io :as io]
            [lab.context-snapshot :as snapshot]
            [lab.project-context :as context]
            [lab.project-lead :as lead]
            [lab.project-lead-test :as fixtures]
            [lab.turn-context :as turn-context]))

(defn sample []
  (let [dir (fixtures/tmp)
        ctx (lead/context {:projects [(lead/new-project)]
                           :messages {lead/id [{:role :user :text "<script>plain text</script>"}]}})
        ref (snapshot/save! (.getPath dir) "cycle" 1000 ctx)
        state {:projects [{:id lead/id :turns [{:id "turn" :cycle-id "cycle" :context-snapshot ref}]}]}]
    {:dir dir :ctx ctx :ref ref :state state}))

(deftest lookup-uses-server-state-and-returns-verified-plain-text
  (let [{:keys [dir ctx state]} (sample)
        result (turn-context/inspect state (.getPath dir) lead/id "turn")]
    (is (= :available (:status result)))
    (is (= (context/serialize ctx) (:text result)))
    (is (not (contains? (:reference result) :path)))
    (is (= :not-found (:status (turn-context/inspect state (.getPath dir) "wrong-project" "turn"))))
    (is (= :not-found (:status (turn-context/inspect state (.getPath dir) lead/id "/etc/passwd"))))))

(deftest absent-legacy-missing-and-mismatch-have-distinct-states
  (let [{:keys [dir state ref]} (sample)
        lookup #(turn-context/inspect % (.getPath dir) lead/id "turn")]
    (is (= :not-recorded (:status (lookup (update-in state [:projects 0 :turns 0] dissoc :context-snapshot)))))
    (let [result (lookup (assoc-in state [:projects 0 :turns 0 :context-snapshot :sha256] "wrong"))]
      (is (= :mismatch (:status result)))
      (is (not (contains? result :text))))
    (java.nio.file.Files/delete (.toPath (io/file (:path ref))))
    (is (= :missing (:status (lookup state))))))

(deftest invalid-reference-and-outside-root-never-read-a-file
  (let [{:keys [dir state ref]} (sample)
        lookup #(turn-context/inspect % (.getPath dir) lead/id "turn")
        outside (fixtures/tmp)
        outside-file (io/file outside "outside.edn")
        link (io/file dir "escape.edn")]
    (spit outside-file "Do not read")
    (java.nio.file.Files/createSymbolicLink (.toPath link) (.toPath outside-file)
      (make-array java.nio.file.attribute.FileAttribute 0))
    (with-redefs [snapshot/read-text (fn [& _] (throw (AssertionError. "File reader must not be reached")))]
      (doseq [changed [(assoc ref :cycle-id "different")
                      (assoc ref :path (.getPath outside-file))
                      (assoc ref :path (.getPath link))
                      (assoc ref :path nil)]]
        (let [result (lookup (assoc-in state [:projects 0 :turns 0 :context-snapshot] changed))]
          (is (= :unavailable (:status result)))
          (is (not (contains? result :text))))))))

(deftest another-cycle-file-and-invalid-metadata-are-refused
  (let [{:keys [dir state ref]} (sample)
        other (snapshot/save! (.getPath dir) "other-cycle" 1001 {:example "other"})
        lookup #(turn-context/inspect (assoc-in state [:projects 0 :turns 0 :context-snapshot] %) (.getPath dir) lead/id "turn")]
    (doseq [r [(assoc other :cycle-id "cycle")
               (assoc ref :version 9) (assoc ref :scope :other)
               (assoc ref :provenance :delivered) (assoc ref :bytes 999999)]]
      (let [result (lookup r)]
        (is (= :unavailable (:status result)))
        (is (not (contains? result :text)))
        (is (not (contains? result :reference)))))
    (is (= :missing (:status (turn-context/inspect state (str (io/file dir "absent")) lead/id "turn"))))))
