(ns dogfood.record-git-review-block
  "Record a host-denied review without invoking or retrying a provider."
  (:require [clajent.git :as git] [clojure.edn :as edn] [clojure.java.io :as io])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest] [java.time Instant]))
(def source-path *file*)
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (spit file (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn -main [prepared-input]
  (let [input-text (slurp prepared-input) input (edn/read-string input-text)
        directory (io/file (:attempt-dir input)) _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        source (slurp source-path) skill-text (slurp (:skill-path input))
        skill (edn/read-string skill-text)
        candidate {:root (:target input) :revision (git/resolve-commit (:target input) "HEAD")
                   :status (git/status (:target input))}
        driver {:root (:library-root input)
                :revision (git/resolve-commit (:library-root input) "HEAD")
                :status (git/status (:library-root input))}
        time (str (Instant/now))
        manifest {:format :clajent.attempt/v1 :id (:id input) :issue 2 :pull-request 3
                  :phase :settled :started-at time :finished-at time
                  :previous-attempts (:previous-attempts input)
                  :intent {:goal "Record the host-rejected review before any provider launch"
                           :scope "Caller-owned local recording only; proposed review did not execute"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "raw/inputs.edn" :inputs-sha256 (sha input-text)}
                  :target candidate :library driver
                  :skills [{:id (:id skill) :version (:version skill)
                            :sha256 (sha skill-text) :content-ref "raw/skill.edn"}]
                  :outcome {:host :not-started :provider :not-started
                            :acceptance :blocked-by-host-approval :integration :not-integrated}
                  :executions [{:kind :agent :provider :claude :status :not-started
                                :requested-options (:provider-options input)
                                :observed {:model nil :effort nil}}]
                  :host-rejection {:action "Transmit prepared private source review bundle to Claude"
                                   :payload-characters (count (:prompt input))
                                   :reason "Automatic approval review requires explicit payload/destination authorization."
                                   :recorded-at time :provider-launched? false :retried? false}
                  :artifacts {:raw "raw/"} :checks [] :lessons ["lessons.md"]
                  :bootstrap-gaps [:manual-host-rejection-recording]}]
    (spit (io/file directory "workflow.clj") source)
    (spit (io/file raw "inputs.edn") input-text)
    (spit (io/file raw "skill.edn") skill-text)
    (spit (io/file raw "proposed-runner.clj") (slurp "dogfood/workflows/agent_attempt.clj"))
    (save! (io/file directory "inputs.edn")
           (select-keys input [:goal :scope :provider :previous-attempts :allowed-writes]))
    (save! (io/file directory "attempt.edn") manifest)
    (prn {:id (:id input) :provider-launched? false :acceptance :blocked-by-host-approval})))
