(ns clajent.cli.hooks
  "Hooks a recipe attaches to the provider turn it drives. Each hook runs
  `cj hook --turn NAME` (see clajent.cli.hook/turn-handlers), so the turn's
  hooks do not depend on the cj plugin being installed.

  Claude takes them through --settings hooks, with --include-hook-events so the
  stream reports every hook that fired. Codex reads hooks from config.toml, but
  per-run hooks through -c and their trust are not confirmed (see
  docs/CODEX-OPTIONS.md), so Codex turns run without them and report
  :hooks :unsupported."
  (:refer-clojure :exclude [run!])
  (:require [clajent.cli.hook :as hook]
            [clajent.cli.receipts :as receipts]
            [clajent.cli.runs :as runs]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def turn-hooks
  "How each turn handler attaches: the hook event, a tool matcher and a timeout."
  {:stop-gate {:event "Stop" :timeout hook/default-stop-timeout-s}
   :deny-writes {:event "PreToolUse"
                 :matcher (str/join "|" (concat (sort hook/write-tools) (sort hook/shell-tools)))
                 :timeout 10}})

(def max-hook-events "Most hook events kept in a report." 50)

(defn- executable [^java.io.File f]
  (when (and (.isFile f) (.canExecute f)) (.getPath f)))

(defn cj-command
  "The cj executable a turn's hooks run: CJ_BIN, then bin/cj next to the bb.edn
  this process runs with (a checkout's bin/cj), then cj on PATH, else \"cj\"."
  []
  (or (not-empty (System/getenv "CJ_BIN"))
      (some-> (System/getProperty "babashka.config") io/file .getAbsoluteFile .getParentFile
              (io/file "bin" "cj") executable)
      (some #(executable (io/file % "cj")) (str/split (or (System/getenv "PATH") "") #":"))
      "cj"))

(defn- quote-arg [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn hook-command
  "The shell command that runs one turn handler, logging decisions to log."
  [cj handler log]
  (str (quote-arg cj) " hook --turn " (name handler) " --log " (quote-arg log)))

(defn claude-settings
  "Claude --settings for the turn handlers: one hook group per handler, and
  CJ_TURN_HOOKS naming them so the plugin's cj hook skips the same built-ins.
  timeouts maps a handler to seconds, overriding turn-hooks' default.

  CJ_TURN_HOOKS is in the session's env, so commands the turn runs inherit it,
  including a nested claude or cj; a nested session without its own value skips
  the plugin's Stop gate too."
  ([handlers cj log] (claude-settings handlers cj log {}))
  ([handlers cj log timeouts]
  {"hooks" (reduce (fn [acc handler]
                     (let [{:keys [event matcher timeout]} (turn-hooks handler)
                           timeout (get timeouts handler timeout)]
                       (update acc event (fnil conj [])
                               (cond-> {"hooks" [{"type" "command" "command" (hook-command cj handler log)
                                                  "timeout" timeout}]}
                                 matcher (assoc "matcher" matcher)))))
                   {} handlers)
   "env" {hook/turn-env (str/join "," (map name handlers))}}))

(defn merge-settings
  "Merge turn hook settings into existing Claude settings: hook groups are
  appended per event, env is merged, and the caller's other keys are kept."
  [existing settings]
  (let [existing (or existing {})]
    (-> existing
        (assoc "hooks" (merge-with (fn [a b] (into (vec a) b))
                                   (let [h (get existing "hooks")] (if (map? h) h {}))
                                   (get settings "hooks")))
        (assoc "env" (merge (get existing "env") (get settings "env"))))))

(defn attach
  "Provider options with the turn handlers attached, and the hook status:
  {:provider-options opts :hooks :attached|:unsupported|:skipped|:off}, with
  :reason for :skipped. handlers are keys of turn-hooks; log is the path the
  handlers append decisions to; timeouts maps a handler to seconds. Claude
  settings already in opts are kept, and their hook groups kept alongside."
  [provider opts handlers {:keys [cj log timeouts]}]
  (when-let [unknown (seq (remove turn-hooks handlers))]
    (throw (ex-info "Unknown turn hook handlers" {:kind :invalid-input :handlers (vec unknown)})))
  (cond
    (not= :claude provider) {:provider-options opts :hooks :unsupported}
    (empty? handlers) {:provider-options opts :hooks :off}
    (and (contains? opts :settings) (not (map? (:settings opts))))
    {:provider-options opts :hooks :skipped
     :reason "provider :settings is a file path or JSON text; turn hooks need settings as a map"}
    :else
    (let [settings (claude-settings handlers (or cj (cj-command)) log timeouts)]
      {:provider-options (-> opts
                             (update :settings merge-settings settings)
                             (assoc :include-hook-events true))
       :hooks :attached})))

(defn read-log
  "The EDN entries cj hook --log wrote, oldest first; [] when the file is absent."
  [log]
  (let [f (io/file log)]
    (if (.isFile f)
      (into [] (comp (remove str/blank?) (map edn/read-string)) (str/split-lines (slurp f)))
      [])))

(defn- parse-output [text]
  (when (and (string? text) (str/starts-with? (str/trim text) "{"))
    (try (json/read-str text) (catch Exception _ nil))))

(defn hook-event
  "A short summary of a Claude hook lifecycle record, or nil for other records."
  [native]
  (when (and (= "system" (get native "type"))
             (#{"hook_started" "hook_response"} (get native "subtype")))
    (let [out (parse-output (or (get native "stdout") (get native "output")))
          decision (or (get-in out ["hookSpecificOutput" "permissionDecision"]) (get out "decision"))]
      (cond-> {:phase (if (= "hook_started" (get native "subtype")) :started :response)}
        (get native "hook_event") (assoc :event (get native "hook_event"))
        (get native "hook_name") (assoc :name (get native "hook_name"))
        (get native "outcome") (assoc :outcome (get native "outcome"))
        (get native "exit_code") (assoc :exit-code (get native "exit_code"))
        decision (assoc :decision decision)))))

(defn- summary [{:keys [block deny message]}]
  (cond-> {}
    block (assoc :blocked? true :reason block)
    deny (assoc :denied? true :reason deny)
    message (assoc :message message)))

(defn report
  "The turn hook report from the handler log entries and the hook events seen.
  :gate counts stop-gate runs (invocations with stop_hook_active are skips) and
  blocks; :denied counts deny-writes denials."
  [handlers entries events]
  (let [gate (filter #(= :stop-gate (:handler %)) entries)
        ran (remove :stop-hook-active gate)
        denied (filter #(and (= :deny-writes (:handler %)) (get-in % [:decision :deny])) entries)]
    (cond-> {}
      (some #{:stop-gate} handlers)
      (assoc :gate {:ran (count ran)
                    :blocked (count (filter #(get-in % [:decision :block]) ran))
                    :last (some-> (last ran) :decision summary)})
      (some #{:deny-writes} handlers)
      (assoc :denied {:count (count denied)
                      :last (some-> (last denied) (#(assoc (summary (:decision %)) :tool (:tool %))))})
      (seq events) (assoc :hook-events (vec (take-last max-hook-events events))))))

(defn run!
  "Run request with clajent.core/run!, attaching the turn handlers to its provider
  options. Returns [result report]: report has :hooks (:attached, :unsupported or
  :off), :gate and :denied for the attached handlers, and :hook-events, the hook
  lifecycle records Claude reported (observed through :on-event, so best effort).
  attach-options may give :log-dir, the directory for the handler log (default
  the system temp directory); the log is deleted when the turn ends. When the
  cj run asked for receipts (see clajent.cli.receipts), the turn writes them,
  with the durable run's id; attach-options' :receipt {:tier} gives the :start
  receipt's :tier."
  ([request handlers] (run! request handlers {} {}))
  ([request handlers execution-options] (run! request handlers execution-options {}))
  ([request handlers execution-options attach-options]
   (let [log (java.io.File/createTempFile "cj-turn-hooks" ".edn" (some-> (:log-dir attach-options) io/file))]
     (try
       (let [{:keys [provider-options hooks reason]}
             (attach (:provider request) (:provider-options request) handlers
                     (-> attach-options (dissoc :log-dir :receipt) (assoc :log (.getPath log))))
             events (atom [])
             on-event (fn [event]
                        (when-let [e (hook-event (:native event))] (swap! events conj e))
                        (when-let [f (:on-event execution-options)] (f event)))
             result (receipts/run! (receipts/context)
                                   (assoc (:receipt attach-options) :run (runs/id))
                                   (cond-> request provider-options (assoc :provider-options provider-options))
                                   (cond-> execution-options (= :attached hooks) (assoc :on-event on-event)))]
         [result (merge {:hooks hooks}
                        (when reason {:hooks-reason reason})
                        (when (= :attached hooks) (report handlers (read-log log) @events)))])
       (finally (.delete log))))))
