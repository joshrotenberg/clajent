(ns clajent.common-control-live-support
  "Gated public native interrupt/settlement/reuse: one provider, two starts, no retry."
  (:require [clajent.common-live-support :as common]
            [clajent.managed-live-support :as managed]
            [clajent.live-support :as live]
            [clajent.session :as session]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files) (java.nio.file.attribute FileAttribute)))

(defn selected-provider [args]
  (case (vec args)
    ["claude"] :claude
    ["codex"] :codex
    (throw (ex-info "Exactly one common control provider is required"
                    {:kind :invalid-input :reason :provider-selection}))))
(defn- require-provider! [provider]
  (when-not (#{:claude :codex} provider)
    (throw (ex-info "Invalid common control provider" {:kind :invalid-input :reason :provider-selection}))))
(defn generation-prompt [provider]
  (str "Write the integers 1 through " (if (= :claude provider) 8000 800)
       ", one per line, without commentary. Do not use tools, read or modify files, access the network, or delegate."))
(defn opening-request [provider cwd]
  (cond-> (common/opening-request provider cwd)
    (= provider :claude) (assoc-in [:provider-options :include-partial-messages] true)))
(defn- require! [accepted? reason]
  (when-not accepted? (throw (ex-info "Common control acceptance failed" {:kind :acceptance :reason reason}))))
(defn- wait-value! [p timeout]
  (let [r (deref p (min timeout 10000) ::expired)]
    (when (= ::expired r) (throw (ex-info "Native signal wait expired" {:kind :harness-timeout :reason :signal-wait})))
    r))
(defn- await! [provider trace turn timeout poll reason]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (common/drain! provider trace turn)
      (let [r (poll)]
        (cond
          (not= :pending (:status r)) (do (common/drain! provider trace turn) r)
          (>= (System/nanoTime) deadline) (throw (ex-info "Common control wait expired" {:kind :harness-timeout :reason reason}))
          :else (recur))))))
(defn- await-active! [provider trace turn timeout]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (common/drain! provider trace turn)
      (let [view (session/turn-snapshot turn)]
        (cond
          (or (:result-realized? view) (not= :pending (:status (session/await-turn turn 1))))
          (throw (ex-info "Root finished before interrupt" {:kind :not-exercised :reason :turn-already-finished}))
          (and (= :running (:phase view)) (not (str/blank? (:text-preview view))))
          (do (require! (= :known (get-in view [:identity :observed :status])) :active-identity)
              (when (= :codex provider)
                (require! (= :known (get-in view [:identity :native-turn-id :status])) :active-turn-id))
              view)
          (>= (System/nanoTime) deadline) (throw (ex-info "No active partial" {:kind :harness-timeout :reason :no-active-partial}))
          :else (do (Thread/sleep 5) (recur)))))))
(defn- root! [provider trace turn timeout]
  (let [r (await! provider trace turn timeout #(session/await-turn turn 20) :root-wait)
        raw (wait-value! (get-in (session/turn-signals turn) [:native :result]) timeout)]
    (common/retain! trace {:stage :root :common-result r :native-result raw})
    [r raw]))
(defn- scoped? [provider connection-id result raw]
  (let [native (get-in raw [:native :terminal]) ref (case provider :claude (:session raw) :codex (:thread raw))]
    (and (map? native) (= connection-id (:connection-id ref))
         (= connection-id (get-in result [:identity :observed :connection-id]))
         (= (:id ref) (get-in result [:identity :observed :id]))
         (case provider
           :claude (and (= "result" (get native "type")) (nil? (get native "parent_tool_use_id"))
                        (= (:id ref) (get native "session_id"))
                        (= (:turn-index raw) (get-in result [:identity :local-turn-index])))
           :codex (and (= (:turn-id raw) (get-in result [:identity :native-turn-id :id]))
                       (= (:turn-id raw) (get native "id")))))))
(defn- no-terminal-action! [provider raw]
  (when (= :codex provider)
    (require! (not-any? #(not (#{"agentMessage" "reasoning" "userMessage"} (get % "type")))
                       (get-in raw [:native :terminal "items"])) :unexpected-action)))
(defn- start-observation! [provider trace turn timeout]
  (let [signal (case provider :claude :session-context :codex :observed-turn)
        value (wait-value! (get-in (session/turn-signals turn) [:native signal]) timeout)]
    (common/retain! trace {:stage :start-observation :signal signal :value value})
    value))

(defn reported-evidence
  "Curated raw diagnostic facts only; never effective identity or normalized accounting."
  [report trace]
  (let [owner (get-in report [:opening-facts :connection :connection-id])
        observed (get-in report [:active-identity :observed])
        init (when (and (= :claude (:provider report)) (= :known (:status observed)))
               (some (fn [record]
                       (let [raw (get-in record [:native-frame :native])]
                         (when (and (= owner (get-in record [:observation :connection-id]))
                                    (= (:id observed) (get raw "session_id"))
                                    (= "system" (get raw "type")) (= "init" (get raw "subtype"))
                                    (nil? (get raw "parent_tool_use_id")))
                           (select-keys raw ["session_id" "model" "permissionMode" "claude_code_version"])))) trace))]
    {:reported-init init
     :terminal-metadata (mapv (fn [record]
                               {:source :native-terminal
                                :status (get-in record [:common-result :status])
                                :identity (get-in record [:common-result :identity])
                                :metadata (select-keys (get-in record [:native-result :native :terminal])
                                                       ["usage" "modelUsage" "total_cost_usd"])})
                             (filter #(= :root (:stage %)) trace))}))

(defn exercise! [request marker timeout]
  (managed/require-live!)
  (require-provider! (:provider request))
  (require! (and (integer? timeout) (<= 1 timeout 90000)) :timeout-budget)
  (require! (and (string? marker) (not (str/blank? marker))) :marker)
  (let [provider (:provider request) h (atom nil) op (atom nil) trace (atom []) closed (atom nil)
        report (atom {:provider provider :status :failed :requested request :start-attempts 0 :interrupt-attempts 0
                      :action-detection-scope :managed-tool-and-request-evidence
                      :effective-generation-model :unknown :usage :unknown :cost-usd :unknown})]
    (try
      (let [opened (session/open! request 5000)]
        (common/retain! trace (dissoc opened :handle))
        (swap! report assoc :opening-status (:status opened) :opening-facts (:opening-facts opened))
        (require! (= :opened (:status opened)) :opening)
        (reset! h (:handle opened))
        (let [id (get-in opened [:opening-facts :connection :connection-id])
              _ (swap! report update :start-attempts inc)
              turn (session/start-turn! @h {:prompt (generation-prompt provider)})
              _ (reset! op turn)
              active (await-active! provider trace turn timeout)
              _ (common/retain! trace {:stage :active :snapshot active})
              _ (start-observation! provider trace turn timeout)
              _ (swap! report assoc :partial-observed? true :active-identity (:identity active))
              _ (swap! report update :interrupt-attempts inc)
              control (session/interrupt! turn)
              receipt (await! provider trace turn (min timeout 10000) #(session/await-control control 20) :receipt-wait)
              signals (:native (session/control-signals control))
              written (wait-value! (:written signals) timeout)
              ack (wait-value! (:acknowledgment signals) timeout)
              correlated? (and (= (:identity active) (:identity receipt))
                               (= :known (get-in receipt [:request-id :status]))
                               (= (:request-id ack) (get-in receipt [:request-id :id]))
                               (= (:request-id ack) (case provider
                                                     :claude (get-in ack [:native "response" "request_id"])
                                                     :codex (get-in ack [:native "id"]))))]
          (common/retain! trace {:stage :control :written written :receipt receipt :native-ack ack})
          (swap! report assoc :control-written-status (:status written) :control-status (:status receipt)
                 :receipt receipt :control-correlated? (boolean correlated?))
          (require! (and (= :written (:status written)) (= :acknowledged (:status receipt)) correlated?) :control-receipt)
          (let [[root raw] (root! provider trace turn timeout)
                terminal (get-in raw [:native :terminal])
                settled? (and (= (:identity active) (:identity root)) (scoped? provider id root raw)
                              (case provider
                                :codex (and (= :interrupted (:status root)) (= "interrupted" (get terminal "status")))
                                :claude (and (= :failed (:status root)) (= "error_during_execution" (get terminal "subtype"))
                                             (true? (get terminal "is_error")))))]
            (swap! report assoc :terminal-status (:status root) :terminal-identity (:identity root)
                   :native-terminal-status (get terminal "status") :native-terminal-subtype (get terminal "subtype")
                   :settlement-matched? (boolean settled?))
            (no-terminal-action! provider raw)
            (require! settled? :interrupt-terminal)
            (let [_ (swap! report update :start-attempts inc)
                  reuse (session/start-turn! @h {:prompt (str "Reply exactly " marker ". Do not use tools, read or modify files, access the network, or delegate.")})
                  _ (reset! op reuse)
                  [result native] (root! provider trace reuse timeout)
                  started (start-observation! provider trace reuse timeout)
                  terminal (get-in native [:native :terminal])
                  matched? (and (scoped? provider id result native)
                                (= (get-in root [:identity :observed]) (get-in result [:identity :observed]))
                                (case provider
                                  :codex (and (= :started (:status started))
                                              (= (:turn-id started) (get-in result [:identity :native-turn-id :id]))
                                              (not= (get-in root [:identity :native-turn-id]) (get-in result [:identity :native-turn-id]))
                                              (= "completed" (get terminal "status")))
                                  :claude (and (= (:id started) (get-in result [:identity :observed :id]))
                                               (= (inc (get-in root [:identity :local-turn-index])) (get-in result [:identity :local-turn-index]))
                                               (= "success" (get terminal "subtype")) (false? (get terminal "is_error")))))
                  marker? (= marker (str/trim (or (:answer result) "")))]
              (no-terminal-action! provider native)
              (swap! report assoc :reuse-status (:status result) :reuse-identity (:identity result)
                     :reuse-matched? (boolean matched?) :reuse-marker-ok? marker?
                     :reuse-snapshot (session/turn-snapshot reuse))
              (require! (and (= :completed (:status result)) matched? marker?) :reuse)
              (swap! report assoc :status :completed :no-observed-actions? true)))))
      (catch Throwable t
        (swap! trace conj {:stage :failure :exception (.getName (class t)) :data (select-keys (ex-data t) [:kind :reason])})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally (when @h
                 (reset! closed (try (session/close! @h)
                                     (catch Throwable _ {:status :failed :error {:kind :transport :reason :cleanup}}))))))
    ;; At most two extra bounded summaries beyond the 2048 normal-record guard.
    (swap! trace conj {:stage :closed :cleanup @closed
                      :available (when @op
                                   (let [p (get-in (session/turn-signals @op) [:native :result])]
                                     (if (realized? p) {:native-result @p} {:root-status :pending})))})
    (let [r (assoc @report :cleanup @closed :reported-evidence (reported-evidence @report @trace))
          r (if (and (= :closed (:status @closed)) (false? (get-in @closed [:connection :alive?]))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "common-control-" (name provider) "-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))

(defn run-smoke! [provider]
  (managed/require-live!)
  (require-provider! provider)
  (let [dir (.toFile (Files/createTempDirectory "clajent-common-control-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) marker (str "CLAJENT_COMMON_CONTROL_" (java.util.UUID/randomUUID))]
    (try
      (let [r (exercise! (opening-request provider cwd) marker 90000)
            files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) []))]
        (cond-> (assoc r :unexpected-files files) (seq files) (assoc :status :failed)))
      (finally (live/delete-tree! dir)))))
