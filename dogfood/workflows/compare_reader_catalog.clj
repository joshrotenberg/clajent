(ns dogfood.compare-reader-catalog
  "Compare explicit retained catalog outcomes before/after this reader repair."
  (:require [clojure.edn :as edn]))
(load-file "dogfood/workflows/reader_boundary_probe.clj")
(defn -main [baseline output]
  (dogfood.reader-boundary-probe/catalog! output)
  (let [before (edn/read-string (slurp baseline)) after (edn/read-string (slurp output))]
    (when-not (= (:rows before) (:rows after))
      (throw (ex-info "Catalog compatibility changed" {:baseline baseline :output output})))
    (prn {:catalog-identical? true :files (count (:rows after))})))
