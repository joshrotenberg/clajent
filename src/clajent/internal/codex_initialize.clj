(ns clajent.internal.codex-initialize
  "Pure input authority for the existing native initialization handshake.
  Input validity is not JSON encoding, server acceptance or capability negotiation.")

(defn timeout? [x] (and (integer? x) (<= 1 x Integer/MAX_VALUE)))

(defn validate!
  "Preserve direct-native map/extension domains and exact errors; return original params."
  [params timeout-ms]
  (when-not (and (timeout? timeout-ms)
                 (map? params) (map? (get params "clientInfo"))
                 (every? #(string? (get-in params ["clientInfo" %])) ["name" "version"]))
    (throw (ex-info "Client info and a positive bounded handshake wait are required"
                    {:kind :invalid-input})))
  (let [caps (get params "capabilities")]
    (when (and (contains? params "capabilities")
               (not (or (nil? caps)
                        (and (map? caps)
                             (or (not (contains? caps "experimentalApi"))
                                 (boolean? (get caps "experimentalApi")))))))
      (throw (ex-info "Invalid experimental capability" {:kind :invalid-input :reason :experimental-capability}))))
  params)
