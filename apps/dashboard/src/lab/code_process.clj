(ns lab.code-process
  "Bounded caller-owned check commands. No shell expansion or provider calls."
  (:refer-clojure :exclude [run!])
  (:require [clojure.java.io :as io])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.concurrent CountDownLatch TimeUnit)))

(defn- observe-children! [process children]
  (with-open [stream (.descendants (.toHandle process))]
    (doseq [child (iterator-seq (.iterator stream))]
      (swap! children assoc (.pid child) child))))

(defn- alive-pids [children]
  (vec (sort (for [[pid handle] @children :when (.isAlive handle)] pid))))

(defn run!
  "Run a trusted argv in cwd with closed stdin and merged stdout/stderr. Write at
  most max-output-bytes to a new log. Enforce a process deadline; retain failures.
  Cleanup covers the root and observed descendants, not escaped processes or
  arbitrary effects outside cwd. Trusted repository checks are not sandboxed."
  [{:keys [argv cwd log timeout-ms max-output-bytes]}]
  (when-not (and (vector? argv) (seq argv) (every? #(and (string? %) (not (.contains % "\u0000"))) argv)
                 (pos-int? timeout-ms) (pos-int? max-output-bytes))
    (throw (ex-info "Check requires argv, timeout and output bound." {:reason :invalid-check})))
  (Files/createFile (.toPath (io/file log)) (make-array FileAttribute 0))
  (let [started (System/nanoTime)
        facts (atom {:output-bytes 0})
        children (atom {})
        done (CountDownLatch. 1)
        builder (doto (ProcessBuilder. ^java.util.List argv)
                  (.directory (io/file cwd)) (.redirectErrorStream true))]
    ;; Avoid accidental provider execution opt-ins and checkout redirection.
    (doseq [key (vec (.keySet (.environment builder)))
            :when (or (.startsWith key "GIT_") (.startsWith key "CLAJENT_LIVE_"))]
      (.remove (.environment builder) key))
    (try
      (let [process (.start builder)
            reader (Thread.
                    (fn []
                      (try
                        (with-open [input (.getInputStream process) output (io/output-stream log)]
                          (let [buffer (byte-array 8192)]
                            (loop []
                              (let [n (.read input buffer)]
                                (when (pos? n)
                                  (let [remaining (- max-output-bytes (:output-bytes @facts))
                                        keep (min n remaining)]
                                    (.write output buffer 0 keep)
                                    (swap! facts update :output-bytes + keep)
                                    (if (> n remaining)
                                      (swap! facts assoc :output-limited? true)
                                      (recur))))))))
                        (catch Exception e (swap! facts assoc :read-error (.getMessage e)))
                        (finally (.countDown done))))
                    "clajent-check-output")]
        (.close (.getOutputStream process))
        (.setDaemon reader true) (.start reader)
        (try
          (let [end (+ started (* 1000000 timeout-ms))
                stop (loop []
                       (observe-children! process children)
                       (cond
                         (:output-limited? @facts) :output-limit
                         (not (.isAlive process)) :exited
                         (>= (System/nanoTime) end) :timed-out
                         :else (do (.waitFor process 25 TimeUnit/MILLISECONDS) (recur))))
                descendants (alive-pids children)]
            (when (or (not= :exited stop) (seq descendants))
              (doseq [handle (vals @children) :when (.isAlive handle)] (.destroyForcibly handle))
              (when (.isAlive process) (.destroyForcibly process)))
            (.waitFor process 1000 TimeUnit/MILLISECONDS)
            (let [drained? (.await done 1000 TimeUnit/MILLISECONDS)
                  exit (when-not (.isAlive process) (.exitValue process))
                  remaining (alive-pids children)
                  status (cond
                           (= :timed-out stop) :timed-out
                           (:output-limited? @facts) :output-limit
                           (or (seq descendants) (seq remaining) (.isAlive process)) :unsettled
                           (or (not drained?) (:read-error @facts)) :output-incomplete
                           (zero? exit) :passed
                           :else :failed)]
              (merge @facts {:status status :argv argv :cwd cwd :log log :exit exit
                             :duration-ms (quot (- (System/nanoTime) started) 1000000)
                             :timeout-ms timeout-ms :max-output-bytes max-output-bytes
                             :cleanup {:coverage :root-and-observed-descendants
                                       :root-alive? (.isAlive process) :remaining-pids remaining}})))
          (finally
            (doseq [handle (vals @children) :when (.isAlive handle)] (.destroyForcibly handle))
            (when (.isAlive process) (.destroyForcibly process))
            (.close (.getInputStream process)))))
      (catch java.io.IOException e
        {:status :start-failed :argv argv :cwd cwd :log log :error (.getMessage e)
         :duration-ms (quot (- (System/nanoTime) started) 1000000)}))))
