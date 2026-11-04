(ns clajent.protocol.paths
  "Where a kernel keeps its state, shared by the kernel and its clients.

   A state directory holds one kernel's journal, its port file (how clients
   find it), its lock (one kernel per directory) and its log. The default is
   $CLAJENT_KERNEL_HOME, else ~/.local/state/clajent/kernel."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]))

(def default-port 7980)

(defn state-dir
  ([] (state-dir nil))
  ([dir] (or dir
             (System/getenv "CLAJENT_KERNEL_HOME")
             (str (System/getProperty "user.home") "/.local/state/clajent/kernel"))))

(defn- in [dir name] (str (io/file dir name)))

(defn journal [dir] (in dir "journal.edn"))
(defn port-file [dir] (in dir "kernel.edn"))
(defn lock-file [dir] (in dir "kernel.lock"))
(defn log-file [dir] (in dir "kernel.log"))

(defn read-port-file
  "The running kernel's {:port :pid ...} as it wrote them, or nil."
  [dir]
  (let [f (io/file (port-file dir))]
    (when (.exists f)
      (try (edn/read-string (slurp f)) (catch Exception _ nil)))))
