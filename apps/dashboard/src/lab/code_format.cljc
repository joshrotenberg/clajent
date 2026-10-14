(ns lab.code-format)

(defn call-label
  "Show recorded duration for completed calls; a missing duration stays unknown."
  [{:keys [role provider status duration-ms]}]
  (str (name role) " · " (name provider) " · " (name status)
       (when (= :completed status)
         (str " · duration " (if (nil? duration-ms) "unknown" (str duration-ms " ms"))))))
