(ns clajent.kernel.daemon
  "The kernel's side of running as a daemon: one kernel per state directory
   (a file lock held for the process lifetime) and a port file that tells
   clients where it listens."
  (:require
   [clajent.protocol.paths :as paths]
   [babashka.process :as p]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (java.io RandomAccessFile)))

(defonce ^:private held (atom nil))

(defn own-pid
  "This process's pid. Babashka has no ProcessHandle; a child shell's parent
   is this process."
  []
  (parse-long (str/trim (:out (p/shell {:out :string} "sh" "-c" "echo $PPID")))))

(defn acquire-lock!
  "Take the state directory's lock, or return nil when another kernel holds
   it. The lock lives until this process exits."
  [dir]
  (io/make-parents (paths/lock-file dir))
  (let [ch (.getChannel (RandomAccessFile. (paths/lock-file dir) "rw"))]
    (if-let [lock (.tryLock ch)]
      (do (reset! held [ch lock]) true)
      (do (.close ch) nil))))

(defn write-port-file!
  "Write the port file in one step, so a reader never sees half of it."
  [dir info]
  (let [target (io/file (paths/port-file dir))
        tmp (io/file (str target ".tmp"))]
    (spit tmp (pr-str info))
    (.renameTo tmp target)))

(defn remove-port-file!
  "Remove the port file if it is still this process's."
  [dir pid]
  (when (= pid (:pid (paths/read-port-file dir)))
    (io/delete-file (paths/port-file dir) true)))
