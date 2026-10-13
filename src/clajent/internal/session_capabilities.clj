(ns clajent.internal.session-capabilities
  "Implemented client surfaces, independent of server support and current admission."
  (:require [clajent.internal.session-data :as data]))

(def common-operations
  {:plan :implemented :open! :implemented :close! :implemented :snapshot :implemented
   :turn-plan :implemented :start-turn! :implemented :turn-signals :implemented
   :await-structured-turn :implemented :await-turn :implemented :turn-snapshot :implemented :next-observation! :implemented
   :interrupt! :implemented :control-signals :implemented :await-control :implemented
   :capabilities :implemented})

(def descriptors
  (into {}
        (for [[provider transport native-only unsupported]
              [[:claude :claude-duplex
                {:permission-reply :implemented}
                {:steer :unsupported :queue :unsupported :command-approval-reply :unsupported}]
               [:codex :codex-app-server
                {:steer :implemented :command-approval-reply :implemented
                 :queue {:add :implemented :list :implemented :update :implemented
                         :delete :implemented :reorder :implemented :selected-start :implemented
                         :requires :initialize-experimental-api-true
                         :source-version "0.162.0"}}
                {:permission-reply :unsupported}]]]
          [provider {:provider provider :transport transport
                     :source :implemented-client-contract :surface :public
                     :common common-operations :native-only native-only :unsupported unsupported
                     :structured-result {:format (if (= :claude provider) :native-structured-output :json-document)
                                         :schema-stage (if (= :claude provider) :opening :turn-start)
                                         :schema-intent :required-object-or-boolean
                                         :schema-validation :not-performed}
                     :text-options (if (= :claude provider) :no-options-container
                                     {:validation :native-authority
                                      :experimental-fields :initialize-experimental-api-true})
                     :unexposed {:root-stream :unexposed :serialized-reference :unexposed
                                 :automatic-turn-adoption :unexposed :alternate-tool-output :unexposed}}])))

(def variants (into {} (map (fn [[p v]] [p (data/literal-contract v)]) descriptors)))
(def contract
  {:schema (into [:or] (map :schema (vals variants)))
   :problem (fn [value]
              (cond
                (not (data/plain-map? value)) {:path [] :reason :not-a-map}
                (not (contains? variants (:provider value))) {:path [:provider] :reason :invalid-value}
                :else ((:problem (get variants (:provider value))) value)))})
(def schema (:schema contract))
(def check (data/checker contract))

(defn descriptor [provider]
  (or (get descriptors provider)
      (throw (ex-info "Unsupported managed-session provider"
                      {:kind :invalid-input :path [:provider] :reason :invalid-value}))))
