(ns dogfood.verify-app-refs
  "Follow-up exact-ref check; loading starts no work."
  (:require [clajent.git :as git] [clajent.history :as history]
            [clajent.run :as run] [clajent.task :as task]
            [clojure.java.io :as io] [clojure.string :as str]))
(def source-path *file*)
(defn sha [s]
  (apply str (map #(format "%02x" (bit-and 255 %))
                  (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String s "UTF-8")))))
(defn save! [file value]
  (io/make-parents file)
  (spit file (binding [*print-length* nil *print-level* nil] (str (pr-str value) "\n"))))
(defn -main [target library-root attempt-dir]
  (let [directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (java.nio.file.Files/createDirectory (.toPath directory) (make-array java.nio.file.attribute.FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        source (slurp source-path) _ (spit (io/file directory "workflow.clj") source)
        target-revision (git/resolve-commit target "HEAD")
        library-revision (git/resolve-commit library-root "HEAD")
        expected {"origin/dashboard-code-work" "8709edb7000972bb1172b3a3221abf3ce2b92412"
                  "origin/apps-paused" "1456e8c156b3178a187694ca5f0f758fb5314457"
                  "origin/apps-main-snapshot" "bf50bc108bd6204d8a1b186f6be17e14898e6b82"
                  "origin/apps-paused-recent-work" "5bea87613e7dc1271d635fec503e454dfa0b8ca3"}
        root (run/run!
              {:name (str "015-" (.getName directory)) :journal-dir (.getAbsolutePath (io/file raw "events"))}
              (fn [ctx]
                (let [status (task/run! ctx {:key :status}
                                        (fn [_] (let [s (git/status target)]
                                                  (save! (io/file raw "status.edn") s)
                                                  {:changes (count (:changes s)) :untracked (count (:untracked s))})))
                      refs (task/run! ctx {:key :exact-refs}
                                      (fn [_]
                                        (let [actual (into {} (map (fn [[ref _]] [ref (git/resolve-commit target ref)]) expected))]
                                          (assert (= expected actual))
                                          (assert (= (git/git target "rev-parse" "origin/apps-paused:apps")
                                                     (git/git target "rev-parse" "8709edb7000972bb1172b3a3221abf3ce2b92412:apps")))
                                          (git/git target "merge-base" "--is-ancestor" "bf50bc108bd6204d8a1b186f6be17e14898e6b82" "origin/apps-paused")
                                          (assert (= "" (git/git target "diff" "--exit-code" "bf50bc108bd6204d8a1b186f6be17e14898e6b82" "origin/apps-paused" "--" "src" "test" "examples" "deps.edn")))
                                          (let [parents (str/split-lines (git/git target "rev-parse" "origin/apps-paused^@"))
                                                later (str/trim (git/git target "rev-parse" "origin/apps-paused:apps"))
                                                main (str/trim (git/git target "rev-parse" "origin/apps-main-snapshot:apps"))]
                                            (assert (= #{"8709edb7000972bb1172b3a3221abf3ce2b92412" "bf50bc108bd6204d8a1b186f6be17e14898e6b82"} (set parents)))
                                            (assert (= "6196ff0a910d257e61224ca870ee3d5f4a926ab5" later))
                                            (assert (= "62798f1eba66743b00d8f55595d30ab9eaedfd92" main))
                                            {:commits actual :merge-parents parents :later-app-tree later :main-app-tree main
                                             :main-ancestor? true :non-app-library-unchanged? true}))))]
                  {:status status :refs refs :exact-app-tree? true})))
        config (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root)
        _ (history/publish! config record) _ (assert (= record (history/read-record config (:id record))))
        receipt {:host (:status root) :checks (:value root)}
        manifest {:format :clajent.attempt/v1 :id (str "015-" (.getName directory)) :issue 15 :phase :settled
                  :previous-attempts ["015/005-final-review"]
                  :intent {:goal "Verify exact documented backup refs and observe Git status API"
                           :workflow-path "workflow.clj" :workflow-sha256 (sha source)}
                  :target {:revision target-revision :dirty? true}
                  :library {:revision library-revision :source-root library-root :source-root-explicit? true}
                  :outcome {:host (:status root) :provider :not-invoked :acceptance (if (= :completed (:status root)) :checks-passed :checks-failed) :integration :not-integrated}
                  :history {:id (:id record) :round-trip? true} :skills [] :checks [receipt]
                  :lessons ["lessons.md"] :artifacts {:raw "raw/" :root "raw/root.edn"}}]
    (save! (io/file raw "root.edn") root)
    (save! (io/file directory "attempt.edn") manifest)
    (save! (io/file directory "checks.edn") receipt)
    (prn receipt)
    (assert (= :completed (:status root)) "Preserve failed ref check before follow-up")))
