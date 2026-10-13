(ns clajent.managed-live-support
  "Separately gated managed smoke; two Claude turns and one Codex turn, no retry."
  (:require [clajent.live-support :as live]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.claude-turn :as claude-turn]
            [clajent.internal.codex-connection :as codex]
            [clajent.internal.codex-thread :as thread]
            [clajent.internal.codex-turn :as codex-turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def marker "CLAJENT_MANAGED_OK")
(def prompt (str "Reply exactly " marker ". Do not use tools, read or modify files, access the network, or delegate."))
(def client {"clientInfo" {"name" "clajent-live" "version" "0.1"}
             "capabilities" {"experimentalApi" false}})
(defn require-live! []
  (when-not (live/live-enabled?)
    (throw (ex-info "Managed tests require CLAJENT_LIVE_TESTS=1" {:kind :live-tests-disabled}))))

(defn claude-options [cwd id]
  {:binary "claude" :cwd cwd :session-id id
   :model (or (System/getenv "CLAJENT_LIVE_CLAUDE_MODEL") "haiku")
   :tools [] :permission-mode "dontAsk" :safe-mode true :strict-mcp-config true
   :max-turns 3 :max-budget-usd 1.0 :no-session-persistence true})
(defn codex-options [cwd]
  {:binary "codex" :cwd cwd
   :argv ["app-server" "--listen" "stdio://" "--disable" "multi_agent"
          "-c" "web_search=\"disabled\""]})
(defn thread-options [cwd]
  (cond-> {:cwd cwd :sandbox "read-only" :approval-policy "never" :ephemeral true
           :developer-instructions "Do not use tools, access files or delegate; answer the literal prompt only."
           :config {"features.multi_agent" false "web_search" "disabled" "model_reasoning_effort" "low"}}
    (System/getenv "CLAJENT_LIVE_CODEX_MODEL") (assoc :model (System/getenv "CLAJENT_LIVE_CODEX_MODEL"))))

(defn- await! [value timeout]
  (let [r (deref value timeout ::timeout)]
    (when (= ::timeout r) (throw (ex-info "Managed smoke wait expired" {:kind :harness-timeout})))
    r))
(defn await-turn!
  "Bounded root wait while draining side observations; timeout is a harness failure."
  [op next-message! timeout]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      ;; Actively drain bounded side observations while awaiting the root result.
      (dotimes [_ 64] (next-message! op 0))
      (let [r (deref (:result op) 20 ::waiting)]
        (cond (not= ::waiting r) r
              (>= (System/nanoTime) deadline) (throw (ex-info "Managed turn wait expired" {:kind :harness-timeout}))
              :else (recur))))))
(defn- diagnostic! [provider report trace closed]
  (when (or (not= :completed (:status report))
            (not= :closed (:phase closed)) (:alive? closed)
            (some #(not (:marker-ok? %)) (:turns report)))
    (let [folder (io/file "work/live-runs")
          file (io/file folder (str "managed-" (name provider) "-" (java.util.UUID/randomUUID) ".edn"))]
      (.mkdirs folder)
      (spit file (pr-str {:report report :trace trace :closed closed}))
      (.getCanonicalPath file))))
(defn- turn-report [r]
  {:status (:status r) :marker-ok? (= marker (str/trim (or (:text r) "")))
   :session-id (or (get-in r [:session :id]) (get-in r [:thread :id]))
   :turn-index (:turn-index r) :turn-id (:turn-id r)
   :event-count (get-in r [:native :event-count])
   :error (select-keys (:error r) [:kind :reason])})

(defn exercise-claude! [options timeout]
  (require-live!)
  (let [conn (claude/open! options) trace (atom []) report (atom {}) closed (atom nil)]
    (try
      (reset! report
              {:provider :claude :status :completed
               :turns (mapv (fn [_]
                              (let [r (await-turn! (claude-turn/start! conn prompt) claude-turn/next-message! timeout)]
                                (swap! trace conj r)
                                (when-not (= :completed (:status r))
                                  (throw (ex-info "Claude managed turn failed" (or (:error r) {:kind :provider}))))
                                (assoc (turn-report r) :requested-id-matched?
                                       (.equalsIgnoreCase ^String (:session-id options) ^String (get-in r [:session :id])))))
                            (range 2))})
      (catch Throwable t (reset! report {:provider :claude :status :failed
                                         :error (select-keys (ex-data t) [:kind :reason])}))
      (finally (claude/close! conn) (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed)
           :diagnostic-file (diagnostic! :claude @report @trace @closed))))

(defn exercise-codex! [options settings timeout]
  (require-live!)
  (let [conn (codex/open! options) trace (atom []) report (atom {}) closed (atom nil)]
    (try
      (let [init (codex/initialize! conn client (min timeout 10000))
            created (await! (:result (thread/start! conn settings)) (min timeout 10000))]
        (swap! trace into [init created])
        (when-not (= :created (:status created))
          (throw (ex-info "Codex thread creation failed" (or (:error created) {:kind :protocol}))))
        (let [op (codex-turn/start! conn (:thread created) prompt)
              r (await-turn! op codex-turn/next-message! timeout)]
          (swap! trace conj r)
          (reset! report {:provider :codex :status (:status r)
                          :initialized? (= :ok (:status init)) :thread-created? true
                          :started-status (:status (await! (:started op) 1000))
                          :turns [(turn-report r)]})))
      (catch Throwable t (reset! report {:provider :codex :status :failed
                                         :error (select-keys (ex-data t) [:kind :reason])
                                         :exception-class (.getName (class t))}))
      (finally (codex/close! conn) (reset! closed (deref (:done conn) 5000 {:phase :cleanup-timeout :alive? true}))))
    (assoc @report :closed-phase (:phase @closed) :child-alive? (:alive? @closed)
           :diagnostic-file (diagnostic! :codex @report @trace @closed))))

(defn run-smoke! [provider]
  (require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-managed-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir)]
    (try
      (assoc (case provider
               :claude (exercise-claude! (claude-options cwd (str (java.util.UUID/randomUUID))) 90000)
               :codex (exercise-codex! (codex-options cwd) (thread-options cwd) 90000))
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
