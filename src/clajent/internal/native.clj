(ns clajent.internal.native
  (:refer-clojure :exclude [run!])
  (:require [clajent.core :as core]
            [clajent.internal.request :as request]))

(defn run! [provider options execution-options]
  (let [common (request/native-request provider options)
        ;; Validate before wrapping so a malformed callback is never disguised as a function.
        _ (request/validate common execution-options)
        host-options (cond-> execution-options
                       (:on-event execution-options)
                       (assoc :on-event (fn [event] ((:on-event execution-options) (:native event)))))
        result (core/run! common host-options)]
    (merge (:native result)
           (select-keys result [:run-id :provider :status :duration-ms :error])
           (if (= provider :claude)
             {:result (get-in result [:native :terminal])
              :session-id (get-in result [:session :id])}
             {:thread-id (get-in result [:session :id])}))))
