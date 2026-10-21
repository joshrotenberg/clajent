(ns dogfood.verify-mainline
  "Caller-owned checks for the app-isolation candidate. Loading is passive."
  (:require [clajent.git :as git] [clajent.history :as history]
            [clajent.run :as run] [clajent.task :as task]
            [clojure.java.io :as io] [clojure.java.shell :as shell]
            [clojure.edn :as edn])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest] [java.time Instant]))
(def source-path *file*)
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (io/make-parents file)
  (spit file (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn hashes []
  (into {} (map (fn [p] [p (sha (slurp p))])
                ["AGENTS.md" "README.md" "bb.edn" "deps.edn" ".gitignore"
                 "docs/DEVELOPMENT.md" "docs/PRODUCT.md" "docs/PARKED-APPS.md"
                 "docs/ISSUE-CADENCE.edn" "dogfood/skills/clajent/git.edn"
                 "dogfood/workflows/park_apps.clj" "dogfood/workflows/agent_attempt.clj"
                 "dogfood/workflows/verify_mainline.clj"])))
(defn -main [target attempt-dir]
  (let [directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        source (slurp source-path) _ (spit (io/file directory "workflow.clj") source)
        before (hashes) base (git/resolve-commit target "HEAD")
        started (str (Instant/now))
        commands [{:key :bb-suite :argv ["bb" "test"]}
                  {:key :jvm-suite :argv ["clojure" "-Srepro" "-M:test"]}]
        _ (save! (io/file directory "inputs.edn") {:base base :candidate-files before :commands commands})
        root (run/run!
              {:name "015-002-verify-app-isolation" :journal-dir (.getAbsolutePath (io/file raw "events"))}
              (fn [ctx]
                (task/map! ctx {:concurrency 2}
                           (fn [ctx {:keys [key argv]}]
                             (task/run! ctx {:key key}
                                        (fn [_]
                                          (let [start (System/nanoTime)
                                                result (apply shell/sh (concat argv [:dir target]))]
                                            (spit (io/file raw (str (name key) ".stdout")) (:out result))
                                            (spit (io/file raw (str (name key) ".stderr")) (:err result))
                                            {:key key :argv argv :exit (:exit result)
                                             :duration-ms (quot (- (System/nanoTime) start) 1000000)
                                             :passed? (= 0 (:exit result))})))) commands)))
        unchanged? (= before (hashes))
        portable? (= "" (git/git target "diff" "HEAD" "--" "src" "test" "examples" "deps.edn"))
        absent? (= "" (git/git target "ls-files" "apps"))
        receipt {:host (:status root) :revision base :candidate-files before
                 :checks (:value root) :unchanged? unchanged? :portable-source-unchanged? portable?
                 :tracked-apps-absent? absent?
                 :passed? (and (= :completed (:status root)) unchanged? portable? absent?
                               (every? :passed? (:value root)))}
        _ (save! (io/file raw "root.edn") root)
        config (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root) _ (history/publish! config record)
        _ (assert (= record (history/read-record config (:id record))))
        manifest {:format :clajent.attempt/v1 :id "015-002-verify-app-isolation" :issue 15
                  :phase :settled :started-at started :finished-at (str (Instant/now))
                  :previous-attempts ["015/001-park-apps"]
                  :intent {:goal "Verify the exact app-isolation candidate without app execution"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "inputs.edn" :inputs-sha256 (sha (slurp (io/file directory "inputs.edn")))}
                  :outcome {:host (:status root) :provider :not-invoked
                            :acceptance (if (:passed? receipt) :checks-passed :checks-failed)
                            :integration :not-integrated}
                  :history {:id (:id record) :round-trip? true} :skills [] :checks [receipt]
                  :lessons ["lessons.md"] :artifacts {:raw "raw/" :root "raw/root.edn"}
                  :bootstrap-gaps [:host-command-and-file-operations]}]
    (save! (io/file directory "checks.edn") receipt)
    (save! (io/file directory "attempt.edn") manifest)
    (prn receipt)
    (assert (:passed? receipt) "Candidate checks failed; retain evidence before follow-up")))
