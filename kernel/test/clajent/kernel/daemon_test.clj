(ns clajent.kernel.daemon-test
  "The daemon as a real background process, each test in its own state dir."
  (:require
   [clajent.client :as a]
   [clajent.client.daemon :as daemon]
   [clajent.kernel.core :as core]
   [clajent.protocol.paths :as paths]
   [clajent.kernel.test-support :as ts]
   [babashka.process :as p]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]))

(defmacro with-state-dir [[sym] & body]
  `(let [~sym (ts/temp-dir)]
     (try ~@body
          (finally (daemon/stop! :state-dir ~sym)))))

(defn- bb
  "Run bb with a subproject's bb.edn (\"kernel\" or \"client\") from that directory."
  [sub & args]
  (let [dir (str (daemon/root) "/" sub)]
    (apply p/shell {:continue true :out :string :err :string :dir dir}
           "bb" "--config" (str dir "/bb.edn") args)))

(deftest ensure-starts-once-and-reuses
  (with-state-dir [dir]
    (is (false? (:running (daemon/status :state-dir dir))))
    (let [first-run (daemon/ensure! :state-dir dir)]
      (is (:running first-run))
      (is (pos-int? (:port first-run)))
      (is (daemon/alive? (:pid first-run)))
      (is (.exists (io/file (paths/journal dir))))
      (testing "a second ensure! finds the same kernel"
        (is (= (:pid first-run) (:pid (daemon/ensure! :state-dir dir))))))))

(deftest one-kernel-per-state-dir
  (with-state-dir [dir]
    (let [{:keys [pid]} (daemon/ensure! :state-dir dir)
          {:keys [exit err]} (bb "kernel" "kernel" "--state-dir" dir "--port" "0")]
      (is (= 1 exit))
      (is (re-find (re-pattern (str "already runs for .*pid " pid)) err)))))

(deftest clients-find-the-daemon-through-the-port-file
  (with-state-dir [dir]
    (daemon/ensure! :state-dir dir)
    (let [c (a/connect :state-dir dir)]
      (is (a/await-live c 5000))
      (is (= dir (:state-dir (a/call c :kernel/info))))
      (a/disconnect c))))

(deftest it-outlives-the-process-that-started-it
  (with-state-dir [dir]
    (let [{:keys [exit]} (bb "client" "-e" (str "(require 'clajent.client.daemon) (clajent.client.daemon/ensure! :state-dir \"" dir "\")"))]
      (is (zero? exit))
      (is (:running (daemon/status :state-dir dir))))))

(deftest a-stale-port-file-is-replaced
  (with-state-dir [dir]
    (io/make-parents (paths/port-file dir))
    (spit (paths/port-file dir) (pr-str {:port 1 :pid 999999 :state-dir dir}))
    (is (:stale (daemon/status :state-dir dir)))
    (let [s (daemon/ensure! :state-dir dir)]
      (is (:running s))
      (is (not= 999999 (:pid s))))))

(deftest stop-shuts-it-down-and-removes-the-port-file
  (let [dir (ts/temp-dir)
        {:keys [pid]} (daemon/ensure! :state-dir dir)
        after (daemon/stop! :state-dir dir)]
    (is (false? (:running after)))
    (is (not (daemon/alive? pid)))
    (is (nil? (paths/read-port-file dir)))))

(deftest only-a-daemon-can-be-shut-down-over-rpc
  (core/reset-state!)
  (let [c (a/connect :kernel :local :ext [])]
    (try
      (is (a/await-live c 5000))
      (is (= :unsupported (try (a/call c :kernel/shutdown) nil
                               (catch clojure.lang.ExceptionInfo e (:code (ex-data e))))))
      (finally (a/disconnect c) (core/reset-state!)))))
