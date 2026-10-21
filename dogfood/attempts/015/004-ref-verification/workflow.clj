(load-file "dogfood/workflows/park_apps.clj")
(ns dogfood.verify-app-refs
  "Follow-up exact-ref check; loading starts no work."
  (:require [clajent.git :as git] [clajent.history :as history]
            [clajent.run :as run] [clajent.task :as task]
            [clojure.java.io :as io]))
(def source-path *file*)
(defn -main [target attempt-dir]
  (let [directory (io/file attempt-dir) _ (io/make-parents directory)
        _ (java.nio.file.Files/createDirectory (.toPath directory) (make-array java.nio.file.attribute.FileAttribute 0))
        raw (io/file directory "raw") _ (.mkdirs raw)
        source (slurp source-path) _ (spit (io/file directory "workflow.clj") source)
        helper (slurp "dogfood/workflows/park_apps.clj") _ (spit (io/file raw "helper.clj") helper)
        expected {"origin/dashboard-code-work" "8709edb7000972bb1172b3a3221abf3ce2b92412"
                  "origin/apps-paused" "1456e8c156b3178a187694ca5f0f758fb5314457"
                  "origin/apps-main-snapshot" "bf50bc108bd6204d8a1b186f6be17e14898e6b82"
                  "origin/apps-paused-recent-work" "5bea87613e7dc1271d635fec503e454dfa0b8ca3"}
        root (run/run!
              {:name "015-004-exact-refs" :journal-dir (.getAbsolutePath (io/file raw "events"))}
              (fn [ctx]
                (let [status (task/run! ctx {:key :status}
                                        (fn [_] (let [s (git/status target)]
                                                  (dogfood.park-apps/save! (io/file raw "status.edn") s)
                                                  {:changes (count (:changes s)) :untracked (count (:untracked s))})))
                      refs (task/run! ctx {:key :exact-refs}
                                      (fn [_]
                                        (let [actual (into {} (map (fn [[ref _]] [ref (git/resolve-commit target ref)]) expected))]
                                          (assert (= expected actual))
                                          (assert (= (git/git target "rev-parse" "origin/apps-paused:apps")
                                                     (git/git target "rev-parse" "8709edb7000972bb1172b3a3221abf3ce2b92412:apps")))
                                          actual)))]
                  {:status status :refs refs :exact-app-tree? true})))
        config (history/store {:root (.getAbsolutePath (io/file raw "history"))})
        record (history/run-record root)
        _ (history/publish! config record) _ (assert (= record (history/read-record config (:id record))))
        receipt {:host (:status root) :checks (:value root)}
        manifest {:format :clajent.attempt/v1 :id "015-004-exact-refs" :issue 15 :phase :settled
                  :previous-attempts ["015/003-review"]
                  :intent {:goal "Verify exact documented backup refs and observe Git status API"
                           :workflow-path "workflow.clj" :workflow-sha256 (dogfood.park-apps/sha source)}
                  :helpers {"raw/helper.clj" (dogfood.park-apps/sha helper)}
                  :outcome {:host (:status root) :provider :not-invoked :acceptance :checks-passed :integration :not-integrated}
                  :history {:id (:id record) :round-trip? true} :skills [] :checks [receipt]
                  :lessons ["lessons.md"] :artifacts {:raw "raw/" :root "raw/root.edn"}}]
    (dogfood.park-apps/save! (io/file raw "root.edn") root)
    (dogfood.park-apps/save! (io/file directory "attempt.edn") manifest)
    (dogfood.park-apps/save! (io/file directory "checks.edn") receipt)
    (prn receipt)
    (assert (= :completed (:status root)) "Preserve failed ref check before follow-up")))
