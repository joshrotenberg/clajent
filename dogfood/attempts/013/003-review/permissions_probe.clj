(ns dogfood.history-permissions
  (:require [clajent.history :as history] [clajent.run :as run]
            [clojure.java.io :as io])
  (:import [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute]))
(defn -main [output]
  (let [root (Files/createTempDirectory "clajent-history-mode-" (make-array FileAttribute 0))
        config (history/store {:root (str root)})
        record (history/run-record (run/run! {:name "synthetic-mode-probe"} (fn [_] :synthetic)))
        path (.resolve root (str (:id record) ".edn"))]
    (try
      (history/publish! config record)
      (let [facts {:os (System/getProperty "os.name")
                   :published-round-trip? (= record (history/read-record config (:id record)))
                   :posix-permissions (sort (map str (Files/getPosixFilePermissions
                                                     path (make-array LinkOption 0))))}]
        (Files/createFile (.toPath (io/file output)) (make-array FileAttribute 0))
        (spit output (str (pr-str facts) "\n"))
        (prn facts))
      (finally (Files/deleteIfExists path) (Files/deleteIfExists root)))))
