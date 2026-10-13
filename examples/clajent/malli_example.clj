(ns clajent.malli-example
  "Optional contract pilot; not a production runner dependency."
  (:require [malli.core :as m]
            [malli.json-schema :as js]
            [clojure.data.json :as json]))

(def Input [:map {:closed true} [:revision :string]])
(def Output [:map {:closed true} ["revision" :string] ["answer" :string]])

(defn checker
  "Compile once; return nil or plain problem data for work/prepare and work/check.
  Exclude runtime schema objects and original values from checker diagnostics."
  [schema]
  (let [explain (m/explainer schema)]
    (fn [value]
      (when-let [report (explain value)]
        {:problems (mapv #(select-keys % [:path :in :type]) (:errors report))}))))

(def work-definition
  {:id :malli-pilot
   :input-check (checker Input)
   :prompt #(str "Review revision " (:revision %))
   :output {:json-schema (json/read-str (json/write-str (js/transform Output)))
            :check (checker Output)}})
