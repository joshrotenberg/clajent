(ns clajent.internal.sqlite
  "pod-sqlite (joshrotenberg/babashka-pod), loaded once per process for
  everything that uses it, and private database files."
  (:require [clojure.java.io :as io]))

(def ^:private loaded (atom nil))

(defn f
  "The pod-sqlite function named fname, loading the pod on first use. pod is
  an executable (a path, or a name on the PATH) or a pod registry
  coordinate, [name version] such as ['joshrotenberg/sqlite \"0.1.0\"]. The
  first pod loaded serves every caller."
  [pod fname]
  (when-not @loaded
    (locking loaded
      (when-not @loaded
        (let [load-pod (requiring-resolve 'babashka.pods/load-pod)]
          (if (vector? pod) (load-pod (symbol (first pod)) (second pod)) (load-pod [pod])))
        (reset! loaded true))))
  (requiring-resolve (symbol "pod.joshrotenberg.sqlite" (name fname))))

(defn owner-only!
  "Set f's mode to mode (\"rw-------\" and the like) where the file system
  has POSIX modes."
  [^java.io.File f mode]
  (try (java.nio.file.Files/setPosixFilePermissions
        (.toPath f) (java.nio.file.attribute.PosixFilePermissions/fromString mode))
       (catch UnsupportedOperationException _ nil)))

(defn create-private!
  "Create db's missing directories 0700 and db itself, empty, 0600."
  [db]
  (let [f (.getAbsoluteFile (io/file db))
        missing (vec (take-while #(not (.exists ^java.io.File %)) (iterate #(.getParentFile ^java.io.File %) (.getParentFile f))))]
    (io/make-parents f)
    (doseq [d missing] (owner-only! d "rwx------"))
    (when (.createNewFile f) (owner-only! f "rw-------"))))

(defn restrict-files!
  "Set db and its -wal, -shm and -journal files, those that exist, to 0600."
  [db]
  (doseq [suffix ["" "-wal" "-shm" "-journal"]
          :let [f (io/file (str db suffix))]
          :when (.exists f)]
    (owner-only! f "rw-------")))
