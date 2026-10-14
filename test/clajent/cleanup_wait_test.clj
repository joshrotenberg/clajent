(ns clajent.cleanup-wait-test
  (:require [clojure.test :refer :all]
            [clojure.java.io :as io]
            [clajent.internal.process :as process]
            [clajent.process-test :as fixture])
  (:import (java.util.concurrent TimeUnit)))

(defn- child! [cwd]
  (.start (doto (ProcessBuilder. ^java.util.List [fixture/fixture-binary "--print"])
            (.directory (io/file cwd))
            (.redirectOutput java.lang.ProcessBuilder$Redirect/DISCARD)
            (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))))

(defn- interrupted-cleanup! [pre-interrupted? two-arity?]
  (fixture/with-fixture [cwd {:mode (if pre-interrupted?
                                    "termination-ignored" "termination-handled")}]
    (let [child (child! cwd)
          observed (promise)
          diagnostics (atom [])
          caller (Thread.
                  (fn []
                    (when pre-interrupted? (.interrupt (Thread/currentThread)))
                    (let [begun (System/nanoTime)]
                      (try
                        (let [facts (if two-arity?
                                      (process/terminate! child #(swap! diagnostics conj %))
                                      (process/terminate! child))]
                          (deliver observed {:facts facts}))
                        (catch InterruptedException error
                          ;; Capture before any test reporting can inspect/clear the flag.
                          (deliver observed {:error error
                                             :interrupted? (.isInterrupted (Thread/currentThread))
                                             :alive? (.isAlive child)
                                             :elapsed-ms (quot (- (System/nanoTime) begun) 1000000)}))))))]
      (try
        (.close (.getOutputStream child))
        (fixture/wait-ready! cwd)
        (is (.isAlive child))
        (.start caller)
        (when-not pre-interrupted?
          (fixture/wait-file! cwd "termination-seen")
          (is (.isAlive child))
          (.interrupt caller))
        (.join caller 2500)
        (is (not (.isAlive caller)) "cleanup does not wait indefinitely")
        (let [result (deref observed 100 :timeout)]
          (is (map? result))
          (is (instance? InterruptedException (:error result)))
          (is (true? (:interrupted? result)))
          (is (false? (:alive? result)) "owned child stopped before exception escapes")
          (is (< (:elapsed-ms result) 2000))
          (is (empty? @diagnostics))
          (is (not (.isAlive child)))
          (is (not (.exists (io/file cwd "cleanup-complete")))
              "forced cleanup does not claim the fixture's graceful cleanup completed"))
        (finally
          (.destroyForcibly child)
          (.waitFor child 1000 TimeUnit/MILLISECONDS)
          (.interrupt caller)
          (.join caller 1000))))))

(deftest already-interrupted-cleanup-stops-child-before-rethrow
  (doseq [two-arity? [false true]]
    (interrupted-cleanup! true two-arity?)))

(deftest interruption-during-grace-stops-child-before-rethrow
  (doseq [two-arity? [false true]]
    (interrupted-cleanup! false two-arity?)))
