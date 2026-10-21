(ns clajent.process-example
  "Ordinary computation, an owned external check, and explicit acceptance."
  (:require [clajent.run :as run] [clajent.task :as task] [clojure.string :as str]))

(defn demo [cwd]
  (run/run! {:name "check-a-small-program"}
    (fn [ctx]
      (let [request (task/run! ctx {:key :prepare}
                      (fn [_] {:argv ["bb" "-e" "(println (reduce + [1 2 3]))"]
                               :cwd cwd :deadline-ms 10000 :stdout-limit-bytes 1024 :stderr-limit-bytes 1024}))
            checked (task/process! ctx {:key :execute} request)]
        (task/run! ctx {:key :accept}
          (fn [_]
            (when-not (and (= :completed (:status checked)) (= "6" (str/trim (get-in checked [:stdout :text]))))
              (throw (ex-info "The requested answer was not verified" {:process checked})))
            {:answer 6 :exit-code (get-in checked [:process :exit-code])
             :capture-complete? (:capture-complete? checked)}))))))

(defn -main [absolute-cwd]
  (let [result (demo absolute-cwd)]
    (prn (select-keys result [:status :value :error]))
    (when-not (= :completed (:status result)) (System/exit 1))))
