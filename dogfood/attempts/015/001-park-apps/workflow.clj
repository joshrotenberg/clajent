(ns dogfood.park-apps
  "Caller-owned mechanical app isolation. Loading starts nothing."
  (:require [clajent.git :as git]
            [clajent.history :as history]
            [clajent.run :as run]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.security MessageDigest]
           [java.time Instant]))
(def source-path *file*)
(defn sha [text]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (MessageDigest/getInstance "SHA-256") (.getBytes ^String text "UTF-8")))))
(defn save! [file value]
  (io/make-parents file)
  (spit file (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn -main [target library-root attempt-dir]
  (let [directory (io/file attempt-dir)
        _ (io/make-parents directory)
        _ (Files/createDirectory (.toPath directory) (make-array FileAttribute 0))
        raw (io/file directory "raw")
        _ (.mkdirs raw)
        source (slurp source-path)
        _ (spit (io/file directory "workflow.clj") source)
        base (git/resolve-commit target "HEAD")
        library (git/resolve-commit library-root "HEAD")
        started (str (Instant/now))
        input {:base base :library-revision library
               :scope "Remove parked apps and their root task aliases, preserving library code"
               :preservation-refs ["origin/apps-paused" "origin/apps-main-snapshot"]}
        _ (save! (io/file directory "inputs.edn") input)
        result
        (run/run!
         {:name "015-001-park-apps" :input input :journal-dir (.getAbsolutePath (io/file raw "events"))}
         (fn [ctx]
           (let [preserved
                 (task/run!
                  ctx {:key :verify-preserved-refs}
                  (fn [_]
                    (let [app-tree (str/trim (git/git target "rev-parse" "origin/dashboard-code-work:apps"))
                          parked-tree (str/trim (git/git target "rev-parse" "origin/apps-paused:apps"))
                          old-main-tree (str/trim (git/git target "rev-parse" "origin/apps-main-snapshot:apps"))
                          main-tree (str/trim (git/git target "rev-parse" "HEAD:apps"))]
                      (assert (= app-tree parked-tree) "Later app work was not preserved exactly")
                      (assert (= old-main-tree main-tree) "Main app baseline was not preserved exactly")
                      {:apps-paused (git/resolve-commit target "origin/apps-paused")
                       :apps-main-snapshot (git/resolve-commit target "origin/apps-main-snapshot")
                       :later-app-tree app-tree :main-app-tree main-tree})))
                 changed
                 (task/run!
                  ctx {:key :remove-apps-and-aliases}
                  (fn [_]
                    (let [file (io/file target "bb.edn")
                          before (slurp file)
                          data (edn/read-string before)
                          aliases '[dashboard:test dashboard:build dashboard:serve]
                          start (str/index-of before " {dashboard:test")
                          end (str/index-of before "  test:live:common:controls")
                          _ (assert (and start end (< start end)))
                          after (str (subs before 0 start) " {" (str/triml (subs before end)))
                          expected (update data :tasks #(apply dissoc % aliases))
                          _ (assert (= expected (edn/read-string after)))
                          paths (str/split-lines (git/git target "ls-files" "apps"))]
                      (spit (io/file raw "bb-before.edn") before)
                      (save! (io/file raw "removed-paths.edn") paths)
                      (git/git target "rm" "-r" "--" "apps")
                      (spit file after)
                      (assert (= "" (git/git target "diff" "HEAD" "--" "src" "test" "examples" "deps.edn")))
                      {:removed-app-files (count paths) :removed-aliases aliases
                       :other-bb-data-unchanged? true :portable-source-unchanged? true})))]
             {:preserved preserved :changed changed})))
        _ (save! (io/file raw "root.edn") result)
        _ (spit (io/file raw "candidate.patch") (git/git target "diff" "HEAD" "--"))
        config (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record result)
        _ (history/publish! config record)
        _ (assert (= record (history/read-record config (:id record))))
        manifest {:format :clajent.attempt/v1 :id "015-001-park-apps" :issue 15 :phase :settled
                  :started-at started :finished-at (str (Instant/now)) :previous-attempts []
                  :intent {:goal (:scope input) :workflow-path "workflow.clj" :workflow-sha256 (sha source)
                           :inputs-path "inputs.edn" :inputs-sha256 (sha (slurp (io/file directory "inputs.edn")))}
                  :target {:revision base :dirty? true}
                  :library {:revision library :source-root-explicit? true}
                  :outcome {:host (:status result) :provider :not-invoked :acceptance :pending :integration :not-integrated}
                  :history {:id (:id record) :round-trip? true} :skills []
                  :checks [] :lessons ["lessons.md"]
                  :artifacts {:root "raw/root.edn" :raw "raw/"}
                  :bootstrap-gaps [:manual-preservation-ref-creation :host-file-operations]}]
    (save! (io/file directory "attempt.edn") manifest)
    (prn {:host (:status result) :checks (:value result) :history-preserved? true})
    (assert (= :completed (:status result)) "Isolation failed; preserve effects before follow-up")))
