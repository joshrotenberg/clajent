(ns clajent.continuation-live-support
  "Gated Claude close/resume probe: two turns, separate children, no retry."
  (:require [clajent.live-support :as live]
            [clajent.managed-live-support :as managed]
            [clajent.internal.claude-duplex :as claude]
            [clajent.internal.claude-turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def recall-prompt
  "What was the recall token in my previous message? Reply with only that token. Do not use tools, read or modify files, access the network, or delegate.")
(defn seed-prompt [token]
  (str "Remember this recall token: " token ". Reply with only that token. "
       "Do not use tools, read or modify files, access the network, or delegate."))
(defn options [cwd id]
  (assoc (managed/claude-options cwd id) :no-session-persistence false))

(defn- retain! [trace value]
  (when (>= (count @trace) 2048)
    (throw (ex-info "Continuation observation limit" {:kind :capacity :reason :trace-limit})))
  (swap! trace conj value))
(defn- observe-side! [op trace index observed-init]
  (when-let [frame (turn/next-message! op 0)]
    (retain! trace {:stage :side :child-index index :frame frame})
    (let [native (:native frame)]
      (when (and (= "system" (get native "type")) (= "init" (get native "subtype"))
                 (nil? (get native "parent_tool_use_id")))
        (reset! observed-init (select-keys native ["session_id" "model" "permissionMode" "claude_code_version"]))))))
(defn- await-turn! [op timeout trace index observed-init]
  (let [deadline (+ (System/nanoTime) (* timeout 1000000))]
    (loop []
      (dotimes [_ 64] (observe-side! op trace index observed-init))
      (let [r (deref (:result op) 20 ::waiting)]
        (cond
          (not= ::waiting r) (do (dotimes [_ 64] (observe-side! op trace index observed-init)) r)
          (>= (System/nanoTime) deadline) (throw (ex-info "Continuation wait expired" {:kind :harness-timeout}))
          :else (recur))))))

(defn- one-turn! [settings prompt token timeout trace index]
  (let [conn (atom nil) op (atom nil) report (atom {}) observed-init (atom {})
        closed (atom {:phase :not-opened :alive? false})]
    (try
      (let [c (claude/open! settings)
            _ (reset! conn c)
            _ (retain! trace {:stage :opened :child-index index :requested-settings settings
                              :prompt prompt :pid (:pid (claude/snapshot c))})
            active (turn/start! c prompt)
            _ (reset! op active)
            r (await-turn! active timeout trace index observed-init)
            expected (or (:session-id settings) (:resume settings))
            observed (get-in r [:session :id])
            terminal (get-in r [:native :terminal])
            success? (and (= "result" (get terminal "type")) (= "success" (get terminal "subtype"))
                          (false? (get terminal "is_error")) (nil? (get terminal "parent_tool_use_id")))]
        (retain! trace {:stage :result :child-index index :result r})
        (reset! report {:status (:status r) :token-ok? (= token (str/trim (or (:text r) "")))
                        :session-id observed :turn-index (:turn-index r) :root-success? (boolean success?)
                        :requested-settings settings :observed-init @observed-init
                        :reported-terminal-metadata (select-keys terminal ["usage" "modelUsage" "total_cost_usd"])
                        :effective-generation-model :unknown
                        :requested-id-matched? (boolean (and (string? expected) (string? observed)
                                                            (.equalsIgnoreCase ^String expected ^String observed)))
                        :event-count (get-in r [:native :event-count])
                        :error (select-keys (:error r) [:kind :reason])}))
      (catch Throwable t
        (swap! trace conj {:stage :failure :child-index index :exception (.getName (class t)) :data (ex-data t)
                          :turn-snapshot (when-let [active @op] (turn/snapshot active))
                          :settled-result (when (and @op (realized? (:result @op))) @(:result @op))})
        (reset! report {:status :failed :requested-settings settings :observed-init @observed-init
                        :error (select-keys (ex-data t) [:kind :reason])}))
      (finally
        (when-let [c @conn]
          (claude/close! c)
          (reset! closed (deref (:done c) 5000 {:phase :cleanup-timeout :alive? true})))
        ;; Bounded closure summary survives observation overflow; no extra native action.
        (swap! trace conj {:stage :closed :child-index index :closed @closed})))
    (assoc @report :pid (when-let [c @conn] (:pid (claude/snapshot c)))
           :closed-phase (:phase @closed) :child-alive? (:alive? @closed))))

(defn- passed? [r]
  (and (= :completed (:status r)) (:root-success? r) (:token-ok? r) (:requested-id-matched? r)
       (= :closed (:closed-phase r)) (false? (:child-alive? r))))
(defn- same-session? [first-turn second-turn]
  (let [a (:session-id first-turn) b (:session-id second-turn)]
    (boolean (and (string? a) (string? b) (.equalsIgnoreCase ^String a ^String b)))))
(defn- distinct-pids? [first-turn second-turn]
  (let [a (:pid first-turn) b (:pid second-turn)]
    (boolean (and (integer? a) (pos? a) (integer? b) (pos? b) (not= a b)))))

(defn exercise! [settings token timeout]
  (managed/require-live!)
  (let [trace (atom [])
        first-turn (one-turn! settings (seed-prompt token) token timeout trace 0)
        ;; Never resume until first result, exact identity/token and cleanup pass.
        second-turn (when (passed? first-turn)
                      (one-turn! (-> settings (dissoc :session-id) (assoc :resume (:session-id settings)))
                                 recall-prompt token timeout trace 1))
        same? (same-session? first-turn second-turn) distinct? (distinct-pids? first-turn second-turn)
        report {:provider :claude
                :status (if (and second-turn (passed? second-turn) same? distinct?) :completed :failed)
                :turns (cond-> [first-turn] second-turn (conj second-turn))
                :resume-attempted? (boolean second-turn) :same-session? same? :distinct-children? distinct?}
        file (io/file "work/live-runs" (str "claude-continuation-" (java.util.UUID/randomUUID) ".edn"))]
    (.mkdirs (.getParentFile file))
    (spit file (pr-str {:report report :trace @trace}))
    (assoc report :diagnostic-file (.getCanonicalPath file))))

(defn run-smoke! []
  (managed/require-live!)
  (let [dir (.toFile (Files/createTempDirectory "clajent-continuation-live-" (make-array FileAttribute 0)))
        cwd (.getCanonicalPath dir) id (str (java.util.UUID/randomUUID))
        token (str "CLAJENT_RECALL_" (java.util.UUID/randomUUID))]
    (try
      (assoc (exercise! (options cwd id) token 90000)
             :unexpected-files (mapv #(.getName ^java.io.File %) (or (.listFiles dir) [])))
      (finally (live/delete-tree! dir)))))
