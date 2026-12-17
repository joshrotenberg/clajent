(ns clajent.mcp
  "Subagent delegation as MCP tools: spawn, follow_up, inspect, wait and
  interrupt over clajent.core turns, served by presa.

  presa is not a dependency of clajent; add io.github.joshrotenberg/presa
  to use this namespace.

  `part` returns the tools as data, {:tools :resources :instructions
  :close!}, for a server assembled from several parts (see presa.bb).
  `server` and `serve!` make a server of this part alone, and `-main`
  serves it over stdio from the command line.

  The MCP client is trusted. Profiles are defaults, not policy: explicit
  fields override them, and a follow_up with a saved_session brings that
  session's own configuration, native options included. :roots and
  :providers are the only limits the server enforces."
  (:require [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clajent.mcp.engine :as engine]
            [clajent.mcp.recipe :as recipe]
            [clajent.mcp.util :refer [guarded json-out kebab-keys-one-level]]
            [clajent.mcp.profiles :as profiles]
            [presa.protocol :as protocol]
            [presa.server :as server]
            [presa.transport.stdio :as stdio]))

;; Tools

(defn- profile-property
  "spawn's profile parameter: the names of profiles as an enum, each listed in
  the description with its provider and model, or effort; a profile with
  several providers lists them."
  [profiles]
  (let [settings (fn [p] (or (:model p) (some->> (:effort p) (str "effort "))))
        summary (fn [[n p]]
                  (let [cs (profiles/candidates p)]
                    (str (name n) " ("
                         (if (< 1 (count cs))
                           (str (str/join " or " (map name cs)) ", balanced")
                           (str/join ", " (keep identity [(some-> (first cs) name)
                                                          (settings (if (profiles/sectioned? p) (get p (first cs)) p))])))
                         ")")))]
    (cond-> {:type :string :description "A named profile; explicit fields override it."}
      (seq profiles) (assoc :enum (mapv (comp name key) (sort-by key profiles))
                            :description (str "A named profile; explicit fields override it. Profiles: "
                                              (str/join ", " (map summary (sort-by key profiles))) ".")))))

(defn- assignment-properties [profiles]
  {:provider {:type :string :enum [:claude :codex]}
   :prompt {:type :string :description "A self-contained assignment."}
   :cwd {:type :string :description "Absolute, existing working directory; defaults to the project when the server sets one."}
   :model {:type :string}
   :effort {:type :string}
   :timeout_ms {:type :integer :description "Deadline for the assignment itself."}
   :idle_timeout_ms {:type :integer
                     :description "Stop the assignment when no provider event arrives for this many ms (stderr does not count)."}
   :ephemeral {:type :boolean :description "Do not persist the native session; it cannot be followed up."}
   :native_options {:type :object :description "Provider options as clajent names them (permission_mode, sandbox, ...)."}
   :profile (profile-property profiles)
   :affinity {:type :string
              :description (str "A lane name. Spawns with the same affinity, profile and cwd continue one "
                                "conversation while it is idle, configured the same way and under the context "
                                "limit; otherwise a fresh one starts. The snapshot's affinity says which.")}
   :affinity_max_context_tokens {:type :integer
                                 :description "Roll the lane once its conversation reaches this many tokens."}
   :worktree {:type :object
              :properties {:branch {:type :string :description "The new branch (default agent/<session>)."}
                           :base {:type :string :description "The commit to start from (default HEAD of cwd)."}}
              :description (str "Run in a new git worktree of cwd's repository, beside its main checkout; {} for "
                                "the defaults. When a run succeeds, what it changed is committed (message: "
                                "commit_message from output_schema's data, if any). The snapshot's worktree has "
                                "the path, branch and commits. Follow-ups run in the same worktree.")}
   :output_schema {:type :object
                   :description "A JSON Schema for the final answer; the result's data holds it."}})

(def ^:private detached-property
  {:type :boolean
   :description (str "Run the turn in a worker process of its own that outlives this server: the run is "
                     "starting until the worker claims it, then running, and any server sharing the store "
                     "can wait on, inspect or interrupt it. Needs a server with a shared sqlite store and a "
                     "launcher. If the worker is killed or the machine restarts the run reads as lost; it is "
                     "never replayed.")})

(defn- spawn-assignment
  "Convert clajent's keys, leaving schemas and native option values as given."
  [args]
  (let [a (kebab-keys-one-level args)]
    (cond-> a
      (map? (:native-options a)) (update :native-options kebab-keys-one-level)
      (map? (:worktree a)) (update :worktree kebab-keys-one-level))))

(defn- saved-session [session]
  (let [s (kebab-keys-one-level session)]
    (cond-> s
      (map? (:config s)) (update :config spawn-assignment))))

(def ^:private run-ref {:type :string :description "A run reference returned by spawn or follow_up."})

(defn tools
  "The seven tools over engine eng. refresh! (default: nothing) runs before
  each spawn, to bring the engine's profiles up to date."
  ([eng] (tools eng (constantly nil)))
  ([eng refresh!]
  [{:name "spawn"
    :description (str "Start one assignment in a fresh conversation with claude or codex. Returns after "
                      "admission with a run reference; use wait or inspect for the result. Fields left "
                      "out come from the named profile.")
    :input-schema {:type :object
                    :properties (assoc (assignment-properties (:profiles @eng))
                                       :detached detached-property
                                       :queue {:type :boolean
                                               :description (str "When the server limits how many runs are live and "
                                                                 "the limit is reached, queue the spawn instead of "
                                                                 "refusing it: it returns state queued and starts "
                                                                 "when a place frees. Wait on or interrupt it like "
                                                                 "any run. Not with affinity.")})
                    :required [:prompt]}
    :handler (fn [args _] (guarded #(do (refresh!) (engine/spawn eng (spawn-assignment args)))))}
   {:name "follow_up"
    :description (str "Start another assignment in an idle conversation, by live session reference or a "
                      "saved_session object from a snapshot. Reuses that session's configuration; a busy "
                      "session is rejected.")
    :input-schema {:type :object
                   :properties {:session {:description "A session reference string, or a saved_session object."}
                                :prompt {:type :string}
                                :timeout_ms {:type :integer}
                                :detached detached-property}
                   :required [:session :prompt]}
    :handler (fn [{:strs [session] :as args} _]
               (guarded #(engine/follow-up eng (if (map? session) (saved-session session) session)
                                           (kebab-keys-one-level (dissoc args "session")))))}
   {:name "inspect"
    :description "A snapshot of one run. Reading it does not consume or change anything."
    :input-schema {:type :object :properties {:run run-ref} :required [:run]}
    :handler (fn [{:strs [run]} _] (guarded #(engine/inspect eng run)))}
   {:name "wait"
    :description (str "Wait until any or all of the runs are finished, or the wait times out "
                      "(condition_met false; the runs keep going). Returns their snapshots.")
    :input-schema {:type :object
                   :properties {:runs {:type :array :items run-ref :minItems 1}
                                :until {:type :string :enum [:any :all]}
                                :timeout_ms {:type :integer :description "Default 30000."}}
                   :required [:runs]}
    :handler (fn [{:strs [runs until timeout_ms]} {:keys [cancelled?]}]
               (guarded #(engine/wait eng runs (cond-> {:cancelled? cancelled?}
                                                 until (assoc :until (keyword until))
                                                 timeout_ms (assoc :timeout-ms timeout_ms)))))}
   {:name "interrupt"
    :description (str "Cancel one run and wait for it to settle. A finished run returns its original "
                      "snapshot. Cancellation does not roll back files or other effects.")
    :input-schema {:type :object :properties {:run run-ref} :required [:run]}
    :handler (fn [{:strs [run]} _] (guarded #(engine/interrupt eng run)))}
   {:name "runs"
    :description (str "List runs, newest first, as compact summaries (inspect has a run's result): run, session, "
                      "state (starting, running or finished), provider, recipe, cwd, project_cwd, started_at, "
                      "owner, whether it is detached, and worktree branch, and for a finished run finished_at and outcome. Includes runs "
                      "of other servers sharing the store; a run whose server exited is shown as lost. Limited "
                      "to the server's project unless all_projects is true; a server with no project needs "
                      "all_projects, project or cwd. Returns at most limit runs (default 50, at most 500).")
    :input-schema {:type :object
                   :properties {:state {:type :string :enum [:starting :running :finished :active]
                                        :description "active is starting and running."}
                                :since {:type :string :description "ISO-8601 instant: runs started at or after it."}
                                :recipe {:type :string :description "A recipe name."}
                                :cwd {:type :string :description "Runs executing in this directory or under it."}
                                :project {:type :string :description "Runs of this project: a checkout and its worktrees."}
                                :all_projects {:type :boolean :description "List every project, not only this server's."}
                                :limit {:type :integer :description "Default 50, at most 500."}}}
    :handler (fn [args _] (guarded #(hash-map :runs (engine/runs eng (kebab-keys-one-level args)))))}
   {:name "status"
    :description (str "Provider health and affinity lanes. A provider is marked after a run on it hits "
                      "its usage limit (until the limit resets) or is rate limited or overloaded (for a "
                      "short while); spawn picks around marked providers and refuses one at its usage "
                      "limit when it is the only choice. Each provider also shows how many runs are live and queued.")
    :input-schema {:type :object :properties {}}
    :handler (fn [_ _] (guarded #(engine/status eng)))}]))

(def instructions
  (str "Delegate work to claude or codex subagents: spawn starts a run and returns at once; "
       "wait (any or all) or inspect reads results; follow_up continues a finished run's "
       "conversation; spawn with affinity keeps related work in one conversation until it grows "
       "too large; spawn with worktree runs work that changes files in its own git worktree and commits it "
       "when the run succeeds; detached true runs a turn in a process that outlives this server; interrupt cancels; runs lists runs across servers; status shows which providers are at a limit. "
       "Write each prompt as a self-contained assignment: "
       "the subagent does not see this conversation. A succeeded outcome means the run "
       "finished, not that its work is correct; check it."))

;; Parts and servers

(defn- override-path
  "The dotted key of a Codex config override entry (the text before its first
  '=', trimmed) as segments, or nil when the entry has no '='."
  [entry]
  (when (string? entry)
    (when-let [i (str/index-of entry "=")]
      (str/split (str/trim (subs entry 0 i)) #"\."))))

(defn- overlaps?
  "True when one path is the other or an ancestor of it."
  [a b]
  (let [n (min (count a) (count b))]
    (= (take n a) (take n b))))

(defn- merge-overrides
  "Later override entries appended to the earlier ones, minus each earlier
  entry whose key equals, contains or sits under a later entry's key: Codex
  rejects overlapping keys, and the later layer is meant to win."
  [earlier later]
  (let [later-paths (keep override-path later)]
    (into (filterv (fn [entry]
                     (let [p (override-path entry)]
                       (not (and p (some #(overlaps? p %) later-paths)))))
                   earlier)
          later)))

(defn- deep-merge
  "Merges b over a, nested maps included; any other value in b replaces a's,
  except a :config-overrides vector directly under :native-options, which is
  merged by merge-overrides. parent is the key holding a and b."
  ([a b] (deep-merge a b nil))
  ([a b parent]
   (if (and (map? a) (map? b))
     (reduce-kv (fn [acc k v]
                  (assoc acc k (cond (not (contains? acc k)) v
                                     (and (= parent :native-options) (= k :config-overrides)
                                          (vector? (acc k)) (vector? v))
                                     (merge-overrides (acc k) v)
                                     :else (deep-merge (acc k) v k))))
                a b)
     b)))

(defn- profile-map
  "Profiles from a map, the path of an EDN file holding one (missing files
  are empty layers; a directory is an error), or a vector of those, merged
  in order: a later profile of the same name is merged over an earlier one,
  nested maps such as :native-options included. Other values, vectors such
  as :allowed-tools among them, are
  replaced, except a :native-options :config-overrides vector (Codex's raw
  config entries), which is appended to the earlier layer's, so a layer adds
  to the overrides before it instead of dropping them; a later override
  replaces an earlier one for the same or an overlapping key (a.b and a.b.c).
  Each merged profile is validated again, so layers that combine
  into an invalid profile (a flat user profile under a sectioned project one)
  are an error naming it."
  [profiles]
  (cond (map? profiles) (into {} (map (fn [[k v]] [(keyword k) (profiles/validate-profile k v)])) profiles)
        (string? profiles) (if (.isDirectory (java.io.File. ^String profiles))
                             (throw (ex-info (str "profiles path is not a file: " profiles) {:path profiles}))
                             (profiles/load-file* profiles))
        (sequential? profiles) (into {} (map (fn [[k v]] [k (profiles/validate-profile k v)]))
                                     (reduce (fn [acc x] (merge-with deep-merge acc (profile-map x))) {} profiles))
        (nil? profiles) {}
        :else (throw (ex-info ":profiles is a map, a path or a vector of them" {:profiles profiles}))))

(defn- profile-files [profiles]
  (cond (string? profiles) [profiles]
        (sequential? profiles) (vec (mapcat profile-files profiles))
        :else []))

(defn- profile-reloader
  "A function that re-reads the profile files in profiles into engine eng
  when any file's existence, modification time or length changed since the
  last good read. A replacement with the same modification time and the same
  length is not noticed. A read that fails throws ex-info naming the problem
  and leaves the engine's profiles as they were, so the next call tries
  again."
  [eng profiles]
  (let [files (profile-files profiles)
        stamp #(mapv (fn [path]
                       (let [f (java.io.File. ^String path)]
                         [(.exists f) (.lastModified f) (.length f)])) files)
        seen (atom (stamp))]
    (fn []
      (when (and (seq files) (not= (stamp) @seen))
        (locking seen
          (let [now (stamp)]
            (when (not= now @seen)
              (let [m (try (profile-map profiles)
                           (catch Exception e
                             (throw (ex-info (str "profiles could not be re-read: " (ex-message e))
                                             {:files files}))))]
                (swap! eng assoc :profiles m)
                (reset! seen now)))))))))

(defn part
  "The delegation tools as a part: {:tools :resources :instructions
  :close! :refresh-profiles!}. :close! cancels and settles the runs still
  going. Options:

  - :profiles  a map of named partial assignments, the path of an EDN file
               holding one, or a vector of those merged in order (user
               profiles, then a project's). Missing files are empty layers,
               including a single path, and are read when they appear; a
               path missing at startup prints one warning line on stderr
               (there is no per-path optional flag). A directory is an error.
               Files are re-read when they disappear or change, before the
               next spawn, recipe call or read of the profiles resource;
               runs already started keep their
               configuration. spawn's profile enum is built here, so a new
               profile name reaches it in a new part. Maps that belong to
               the caller or the provider (output schema, settings, env)
               should use string keys: a saved session's JSON turns keyword
               keys into snake_case and follow_up converts only the levels
               clajent names.
  - :providers  allowed providers (default [:claude :codex])
  - :roots  directories an assignment's cwd must be under
  - :default-cwd  working directory when neither spawn nor its profile sets one
  - :execution-options  passed to clajent.core/start!
  - :choose-provider  picks the provider when a profile names several (see
                      clajent.mcp.engine/engine)
  - :affinity  limits for affinity lanes, {:max-context-tokens :max-runs} (see
               clajent.mcp.engine/engine)
  - :store  a clajent.mcp.store/Store shared with other servers (see
            clajent.mcp.engine/engine); the caller opens and closes it
  - :launcher  what starts a detached run's worker (see
               clajent.mcp.engine/engine, and clajent.internal.detached/launcher
               for a reference one); with it and a sqlite :store, spawn and
               follow_up take detached true"
  ([] (part {}))
  ([{:keys [profiles] :as opts}]
   (doseq [path (profile-files profiles)
           :when (not (.exists (java.io.File. ^String path)))]
     (binding [*out* *err*] (println "clajent-mcp: warning: profiles file not found:" path)))
   (let [eng (engine/engine (assoc opts :profiles (profile-map profiles)))
         refresh! (profile-reloader eng profiles)]
     {:tools (tools eng refresh!)
      :resources [{:uri "clajent-mcp://profiles" :name "profiles" :mime-type "application/edn"
                   :description "The profiles spawn accepts, as EDN."
                   :handler (fn [_] (refresh!) (with-out-str (pprint/pprint (:profiles @eng))))}]
      :instructions instructions
      :engine eng
      :refresh-profiles! refresh!
      :close! #(engine/close! eng)})))

(defn recipe-part
  "A part with a tool per recipe in recipes (see clajent.mcp.recipe), run on
  the engine of agent-part, a part from `part`, and instructions that list
  them. project is the default cwd."
  [agent-part recipes project]
  (cond-> {:tools (recipe/tools (:engine agent-part) recipes project
                                {:json-out json-out
                                 :guarded (fn [f] (guarded #(do ((or (:refresh-profiles! agent-part) (constantly nil)))
                                                                (f))))})}
    (seq recipes) (assoc :instructions (recipe/instructions recipes))))

(defn server
  "A presa server of a part alone, and the part, for its :close!:
  [server part]."
  [opts]
  (let [p (part opts)]
    [(server/server {:name "clajent-mcp" :version "0.0.0" ; x-release-please-version
                     :versions protocol/versions
                     :instructions (:instructions p)
                     :tools (:tools p)
                     :resources (:resources p)})
     p]))

(defn serve!
  "Serve the delegation tools over stdio until stdin closes, then settle
  what is still running."
  [opts]
  (let [[srv p] (server opts)]
    (try (stdio/serve! srv)
         (finally (binding [*out* *err*] (println "clajent-mcp: closing" ((:close! p))))))))

(defn- flag-values [args flag] (keep (fn [[a b]] (when (= flag a) b)) (partition 2 1 args)))

(defn -main
  "clajent-mcp [--profiles path] [--root dir ...] [--provider claude|codex ...]"
  [& args]
  (serve! (cond-> {:profiles (or (seq (flag-values args "--profiles"))
                                 (filterv #(.isFile (java.io.File. ^String %)) [(profiles/default-path)]))}
            (seq (flag-values args "--root")) (assoc :roots (vec (flag-values args "--root")))
            (seq (flag-values args "--provider")) (assoc :providers (mapv keyword (flag-values args "--provider")))))
  (shutdown-agents))
