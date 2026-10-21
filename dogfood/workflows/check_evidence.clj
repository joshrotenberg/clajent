(ns dogfood.check-evidence
  "Verify selected evidence against retained local inputs; loading is passive."
  (:require [clajent.internal.toolkit :as toolkit]
            [clajent.run :as run]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn -main []
  (let [all (file-seq (io/file "dogfood"))
        public-edn (filter #(and (.isFile %) (str/ends-with? (.getName %) ".edn")
                                 (not (str/includes? (.getPath %) "/raw/"))) all)
        manifests (filter #(and (= "attempt.edn" (.getName %))
                                 (str/includes? (.getPath %) "dogfood/attempts/")) public-edn)
        skill-files (filter #(str/includes? (.getPath %) "dogfood/skills/") public-edn)
        skills (map (fn [file]
                      (let [skill (first (toolkit/read-values file))]
                        [(:id skill) (:version skill) (sha (slurp file))])) skill-files)]
    (doseq [file public-edn] (assert (= 1 (count (toolkit/read-values file))) (str file)))
    (doseq [file manifests]
      (let [m (first (toolkit/read-values file)) directory (.getParentFile file)]
        (assert (= :settled (:phase m)) (str file))
        (assert (= (get-in m [:intent :workflow-sha256])
                   (sha (slurp (io/file directory "workflow.clj")))) (str file))
        (when-let [input-hash (get-in m [:intent :inputs-sha256])]
          (assert (= input-hash (sha (slurp (io/file directory (get-in m [:intent :inputs-path]))))) (str file)))
        (doseq [skill (:skills m)]
          (assert (= (:sha256 skill) (sha (slurp (io/file directory (:content-ref skill))))) (str file))
          (assert (some #{[(:id skill) (:version skill) (:sha256 skill)]} skills) (str file))
          (when-let [context (:rendered-ref skill)]
            (assert (= (:rendered-sha256 skill) (sha (slurp (io/file directory context)))) (str file))))))
    (doseq [path skill-files]
      (let [skill (first (toolkit/read-values path)) target (:namespace skill)]
        (require target)
        (doseq [operation (keys (:operations skill))]
          (assert (= (str target) (namespace operation)) (str operation))
          (assert (contains? (ns-publics target) (symbol (name operation))) (str operation)))))
    (let [journals (filter #(and (.isFile %) (= "events.edn" (.getName %))) all)]
      (doseq [file journals] (assert (seq (run/read-events file)) (str file)))
      (prn {:public-edn (count public-edn) :attempt-pins (count manifests)
            :skill-definitions (count skill-files) :contiguous-journals (count journals)}))))
