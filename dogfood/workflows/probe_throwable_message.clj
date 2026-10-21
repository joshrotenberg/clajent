(ns dogfood.probe-throwable-message
  "JVM-only diagnostic formatting probe; no process/provider is launched."
  (:require [clajent.proc :as proc]))
(defn -main [cwd]
  (let [failure (proxy [RuntimeException] []
                  (getMessage [] (throw (IllegalStateException. "message conversion failed"))))
        result (with-redefs-fn {(ns-resolve 'clajent.proc 'launch!) (fn [_] (throw failure))}
                 #(proc/run! {:argv ["synthetic-not-launched"] :cwd cwd}))]
    (assert (= :failed (:status result)))
    (assert (= :executable (get-in result [:error :kind])))
    (assert (= "Unprintable subprocess failure" (get-in result [:error :message])))
    (assert (nil? (get-in result [:process :pid])))
    (prn {:diagnostic-formatting :passed :child-launched? false})))
