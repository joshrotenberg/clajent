(ns clajent.codex-structured-live-support
  "One gated owned structured-answer turn, with independent final JSON checking."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.internal.codex-connection :as connection]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as turn]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(defn schema [marker]
  {"type" "object" "properties" {"marker" {"type" "string" "enum" [marker]}
                                     "value" {"type" "integer" "enum" [7]}}
   "required" ["marker" "value"] "additionalProperties" false})
(defn answer-valid? [marker text]
  ;; A checker for this exact probe contract, not a general JSON Schema validator.
  (try
    (let [reader (java.io.PushbackReader. (java.io.StringReader. text) 4096)
          answer (json/read reader)]
      (and (str/blank? (slurp reader)) (map? answer) (= #{"marker" "value"} (set (keys answer)))
           (= marker (get answer "marker")) (integer? (get answer "value"))
           (= 7 (get answer "value"))))
    (catch Exception _ false)))
(defn turn-options [marker]
  {:output-schema (schema marker) :effort "low" :summary "none"
   :approval-policy "never" :approvals-reviewer "user"
   :sandbox-policy {"type" "readOnly"}})
(defn thread-options [cwd]
  (-> (managed/thread-options cwd)
      (assoc :approvals-reviewer "user")
      (update :config merge {"features.shell_tool" false "features.apps" false})))
(defn codex-options [cwd]
  (update (managed/codex-options cwd) :argv into ["--disable" "shell_tool" "--disable" "apps"]))
(defn- await! [p timeout]
  (let [r (deref p timeout ::timeout)]
    (when (= ::timeout r) (throw (ex-info "Structured probe wait expired" {:kind :harness-timeout}))) r))
(defn- retain! [trace value]
  (when (>= (count @trace) 2048)
    (throw (ex-info "Structured probe trace limit" {:kind :capacity :reason :trace-limit})))
  (swap! trace conj value))
(defn- inspect-frame! [trace frame]
  (when frame
    (retain! trace frame)
    (let [item (get-in frame [:params "item"]) type (get item "type")]
      (when (or (= :request (:type frame))
                (and type (not (#{"agentMessage" "reasoning" "userMessage"} type))))
        (throw (ex-info "Structured probe observed an unexpected action"
                        {:kind :acceptance :reason :unexpected-action}))))))
(defn- await-final! [op timeout trace]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (inspect-frame! trace (turn/next-message! op 0)))
      (let [r (deref (:result op) 20 ::waiting)]
        (cond
          (not= ::waiting r) (do (dotimes [_ 64] (inspect-frame! trace (turn/next-message! op 0))) r)
          (>= (System/nanoTime) deadline) (throw (ex-info "Structured answer timed out" {:kind :harness-timeout}))
          :else (recur))))))

(defn exercise! [options settings marker timeout]
  (managed/require-live!)
  (let [conn (connection/open! options) trace (atom []) report (atom {:provider :codex :status :failed
          :requested-turn-options (turn-options marker) :requested-thread-settings settings
          :effective-model :unknown :usage :unknown :cost-usd :unknown})
        active (atom nil) closed (atom nil)]
    (try
      (let [init (connection/initialize! conn managed/client (min timeout 10000))
            _ (retain! trace init)
            _ (swap! report assoc :initialized? (= :ok (:status init)))
            created (await! (:result (thread/start! conn settings)) (min timeout 10000))
            _ (retain! trace created)
            _ (swap! report assoc :observed-thread-settings
                     (select-keys (get (:native created) "result")
                                  ["model" "modelProvider" "reasoningEffort" "approvalPolicy"
                                   "approvalsReviewer" "sandbox" "serviceTier"]))]
        (when-not (= :created (:status created))
          (throw (ex-info "Structured thread failed" (or (:error created) {:kind :protocol}))))
        (let [ref (:thread created)
              prompt (str "Return only the JSON object with marker " (json/write-str marker)
                          " and integer value 7. Do not use tools, read or modify files, access the network, or delegate.")
              op (turn/start! conn ref prompt (turn-options marker))
              _ (reset! active op)
              started (await! (:started op) (min timeout 10000))
              _ (retain! trace started)
              _ (swap! report assoc :thread-id (:id ref) :turn-id (:turn-id started)
                       :started-status (:status started))
              result (await-final! op timeout trace)
              _ (retain! trace result)
              scoped? (and (= (:id ref) (get-in result [:thread :id]))
                           (some? (:turn-id started)) (= (:turn-id started) (:turn-id result)))
              valid? (answer-valid? marker (:text result))
              no-actions? (every? #(#{"agentMessage" "reasoning" "userMessage"} (get % "type"))
                                 (get-in result [:native :terminal "items"]))]
          (swap! report assoc :terminal-status (:status result)
                 :terminal-native-status (get-in result [:native :terminal "status"])
                 :terminal-scoped? (boolean scoped?) :answer-valid? (boolean valid?)
                 :no-observed-actions? (boolean no-actions?) :start-params (:start-params result)
                 :error (select-keys (:error result) [:kind :reason])
                 :status (if (and (= :started (:status started)) (= :completed (:status result))
                                  (= "completed" (get-in result [:native :terminal "status"]))
                                  scoped? valid? no-actions?) :completed :failed))))
      (catch Throwable t
        (when-let [op @active]
          (swap! trace conj {:turn-snapshot (turn/snapshot op)
                            :settled-result (when (realized? (:result op)) @(:result op))}))
        (swap! trace conj {:exception (.getName (class t)) :data (ex-data t)})
        (swap! report assoc :status :failed :error (select-keys (ex-data t) [:kind :reason])))
      (finally
        (connection/close! conn)
        (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (let [r (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed))
          r (if (and (= :closed (:closed-phase r)) (false? (:child-alive? r))) r (assoc r :status :failed))
          file (io/file "work/live-runs" (str "codex-structured-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs (.getParentFile file))
      (spit file (pr-str {:report r :trace @trace :closed @closed}))
      (assoc r :diagnostic-file (.getCanonicalPath file)))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-codex-structured-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) marker (str "CLAJENT_JSON_" (java.util.UUID/randomUUID))]
    (try
      (let [r (exercise! (codex-options cwd) (thread-options cwd) marker 90000)
            files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) []))]
        (cond-> (assoc r :unexpected-files files) (seq files) (assoc :status :failed)))
      (finally (live/delete-tree! dir)))))
