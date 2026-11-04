(ns clajent.cli.runs
  "Durable cj runs over clajent.durable: cj run NAME --durable, cj runs,
  cj resume and cj respond.

  A cj run is durable when it is given --durable or the recipe's ns metadata
  has :cj/durable true. Its journal is ROOT/ID/journal.edn (see root and
  clajent.durable/run!), and its :input records the recipe, its argument
  strings and the directory it started in. cj resume ID runs the recipe again
  with those arguments, from that directory, under the same id, so steps that
  completed return their stored values. The recipe's result is realized inside
  the run (a lazy seq in it becomes a list) and journaled when it is plain EDN;
  cj resume of a completed run prints it without running the recipe again. A
  result with :cj/printed true in its metadata (the recipe printed its own
  output, as extract --csv does) is journaled with that mark, so cj resume
  prints nothing on stdout for it either, and its :status or :ok? still sets
  the exit status.

  A recipe takes part through context, the run's durable context (nil when the
  run is not durable), id, the run's id, and step, whose body can ask retry? whether an earlier
  attempt started it and left it unfinished. task/run!, task/agent! and
  task/process! on that context, including those inside task/map!, are
  memoized by task path, and clajent.durable/gate! on it survives a restart.
  task/map! itself is not a step. Code outside steps runs again on every
  resume and must be safe to repeat.

  A recipe that goes on past a gate that is waiting, as ship does for its other
  pull requests, can stop at the end by throwing ex-info with :kind
  :durable-waiting, the gate's :gate path, and :cj/result, what it has done so
  far: the run waits at that gate, and cj prints its summary with :result. A
  recipe that goes on past a failure can throw ex-info with :cj/result and
  another :kind instead of returning: the run ends :failed rather than
  completed, so cj resume runs it again (a completed run is not), and cj
  prints its summary with :status :failed, :result and a cj resume hint, and
  exits 1."
  (:require [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.durable :as durable]
            [clajent.internal.durable :as durable-runtime]
            [clajent.internal.toolkit :as t]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk])
  (:import (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)))

(defn root
  "The directory durable cj runs are kept in: $XDG_STATE_HOME/cj/runs when
  XDG_STATE_HOME is an absolute path, else HOME/.local/state/cj/runs."
  [env home]
  (let [state (get env "XDG_STATE_HOME")]
    (.getPath (io/file (if (and (not (str/blank? state)) (.isAbsolute (io/file state)))
                         state
                         (io/file home ".local" "state"))
                       "cj" "runs"))))

(defn default-root
  "root for this process's environment and user.home."
  []
  (root (System/getenv) (System/getProperty "user.home")))

(def ^:dynamic *context* nil)

(defn context
  "The clajent.durable context of the durable cj run the calling recipe runs
  in, or nil when the run is not durable."
  []
  *context*)

(def ^:private ^:dynamic *id* nil)

(defn id
  "The id of the durable cj run the calling recipe runs in, as cj resume takes
  it, or nil when the run is not durable."
  []
  *id*)

(def ^:private ^:dynamic *retry* false)

(defn retry?
  "Within f of (step key f), whether an earlier attempt of the durable cj run
  started the step and did not complete it, so f may find what that attempt
  left half done. False outside a durable run."
  []
  *retry*)

(defn step
  "(f) run as the step key of the current durable cj run, so a resumed run
  returns its stored value without calling f; outside a durable run, (f).
  Within f, retry? says whether an earlier attempt started the step."
  [key f]
  (if-let [ctx (context)]
    (let [started (get-in @(:state (durable-runtime/runtime ctx)) [:steps (conj (:path ctx) key) :starts] 0)]
      (task/run! ctx {:key key} (fn [_] (binding [*retry* (pos? started)] (f)))))
    (f)))

(defn stored?
  "Whether the current durable cj run has completed the step key, so step
  would return its stored value; false outside a durable run."
  [key]
  (if-let [ctx (context)]
    (= :completed (get-in @(:state (durable-runtime/runtime ctx)) [:steps (conj (:path ctx) key) :status]))
    false))

(defn durable-args
  "[durable? args] for cj run of the recipe entry with argument strings args:
  durable? when args include --durable or the recipe declares :cj/durable
  true, and args without --durable."
  [entry args]
  [(boolean (or (some #{"--durable"} args) (recipes/durable? entry)))
   (vec (remove #{"--durable"} args))])

(defn- canonical [path] (.getCanonicalPath (io/file path)))

(def ^:private stamp (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss") ZoneOffset/UTC))

(defn new-id
  "An id no run under root has: the recipe name, the UTC time and random hex,
  as in work-issues-20261029-153012-3fa2c1."
  [root recipe-name]
  (let [prefix (-> (str/replace recipe-name #"[^A-Za-z0-9._-]" "-")
                   (str/replace #"^[^A-Za-z0-9]+|[^A-Za-z0-9]+$" ""))
        prefix (if (str/blank? prefix) "run" (subs prefix 0 (min 64 (count prefix))))]
    (loop []
      (let [id (format "%s-%s-%06x" prefix (.format stamp (Instant/now)) (rand-int 0x1000000))]
        (if (.exists (io/file root id)) (recur) id)))))

(defn- pending-gates [status]
  (vec (for [gate (vals (:gates status)) :when (= :pending (:status gate))]
         (cond-> {:gate (:path gate) :message (:message gate) :choices (:choices gate)}
           (some? (:data gate)) (assoc :data (:data gate))))))

(defn summary
  "A durable run's clajent.durable/status as cj runs lists it: :id, :recipe,
  :args, :cwd, :status, :started-at and :updated-at (the time of its last
  journal record), :gates when some are pending, :stopped-at when its owner
  recorded a deliberate stop (clajent.durable/status), and :error, the message
  of the last attempt's failure."
  [root status]
  (let [{:keys [recipe args cwd]} (:input status)
        gates (pending-gates status)]
    (cond-> {:id (:id status) :recipe recipe :args args :cwd cwd :status (:status status)
             :started-at (:started-at status)
             :updated-at (:at (peek (durable/journal {:root root :id (:id status)})))}
      (seq gates) (assoc :gates gates)
      (:stopped-at status) (assoc :stopped-at (:stopped-at status))
      (:error status) (assoc :error (get-in status [:error :message])))))

(defn list-runs
  "cj runs: the durable runs under root that started in cwd, or every one when
  all?, newest first."
  [root cwd all?]
  (let [here (canonical cwd)]
    (->> (durable/runs root)
         (filter #(or all? (= here (get-in % [:input :cwd]))))
         (map #(summary root %))
         (sort-by #(some-> (:started-at %) Instant/parse) #(compare %2 %1))
         vec)))

(defn- status! [root id]
  (or (durable/status {:root root :id id})
      (throw (ex-info (str "No durable run " (pr-str id)) {:kind :not-found :id id :hint "cj runs --all"}))))

(defn- progress?
  "Whether a run kept something a resume would not do again: a completed step
  or a gate."
  [status]
  (boolean (or (some #(= :completed (:status %)) (vals (:steps status)))
               (seq (:gates status)))))

(def ^:private final-kinds
  "Error kinds a resume runs into again: the step's restart counts stay."
  #{:durable-restart-limit :durable-interrupted})

(defn- outcome
  "What cj prints for a durable run's status: value when it completed, its
  summary with a hint when it waits at a gate, and with :result value when
  the recipe stopped there with :cj/result (see the ns doc). A failed run
  whose recipe threw :cj/result prints the same summary, with :status :failed
  (so cj exits 1), :result value and a cj resume hint. Any other status throws with
  the error's data and the run's :run-id, and a cj resume hint when the error
  has none, the run kept progress (without it a resume would only start
  over), and the error is not one a resume runs into again."
  [root status value]
  (let [id (:id status)]
    (case (:status status)
      :completed value
      :waiting (cond-> (assoc (summary root status)
                              :hint (str "cj respond " id " GATE CHOICE, then cj resume " id))
                 (some? value) (assoc :result value))
      (let [{:keys [message data] error-class :class} (:error status)]
        (if (and (= :failed (:status status)) (some? value))
          (assoc (summary root status) :hint (str "cj resume " id) :result value)
          (throw (ex-info (if (str/blank? message)
                            (str "Durable run " id " " (name (:status status)) (some->> error-class (str ": ")))
                            message)
                          (merge (when (and (progress? status) (not (final-kinds (:kind data))))
                                   {:hint (str "cj resume " id)})
                                 data {:run-id id}))))))))

(defn- realized
  "value with every seq in it that is not a list, such as a lazy seq, made a
  list, so it is realized now and prints as it would have."
  [value]
  (walk/postwalk #(if (and (seq? %) (not (list? %))) (apply list %) %) value))

(defn- printed?
  "Whether value's metadata has :cj/printed true: the recipe printed its own
  output, so cj does not print value (see clajent.cli)."
  [value]
  (boolean (:cj/printed (meta value))))

(defn- storable
  "value as the journal keeps it: nil when it is not plain EDN, and
  {::printed value} when it is printed?, since the journal drops metadata."
  [value]
  (try (t/data! (if (printed? value) {::printed value} value))
       (catch clojure.lang.ExceptionInfo _ nil)))

(defn- stored
  "A journaled value as the recipe returned it: the inverse of storable."
  [value]
  (if (and (map? value) (= [::printed] (keys value)))
    (vary-meta (::printed value) assoc :cj/printed true)
    value))

(defn- execute! [root id cwd entry args main]
  (let [value (atom nil)
        status (durable/run! {:name (:name entry) :id id :root root
                              :input {:recipe (:name entry) :args args :cwd cwd}}
                             ;; Realized in the run, so steps a lazy result calls are journaled.
                             (fn [ctx]
                               (binding [*context* ctx *id* id]
                                 (try (storable (reset! value (realized (main))))
                                      (catch clojure.lang.ExceptionInfo e
                                        ;; A recipe that stops at a waiting gate, or fails, may say what it did first.
                                        (reset! value (some-> (:cj/result (ex-data e)) realized))
                                        (throw e))))))]
    (outcome root status @value)))

(defn run-recipe!
  "Run the recipe entry with argument strings args from directory cwd as a new
  durable run under root, after checking args. Prints `cj: durable run ID` on
  stderr before it starts. Returns the recipe's value when the run completes,
  or its summary with :hint when it waits at a gate; throws with :run-id
  when it fails."
  [{:keys [root cwd entry args]}]
  (let [main (recipes/recipe-main entry args)
        id (new-id root (:name entry))]
    (binding [*out* *err*] (println "cj: durable run" id))
    (execute! root id (canonical cwd) entry (vec args) main)))

(defn resume!
  "cj resume ID: run the durable run id under root again with the recipe and
  arguments it started with, so its completed steps return their stored
  values. cwd must be the directory it started in. Returns as run-recipe!
  does. A completed run is not run again: this returns its journaled result,
  nil when that was not plain EDN, with :cj/printed true in its metadata
  again when the recipe returned it so, and notes it on stderr."
  [{:keys [root cwd id]}]
  (let [status (status! root id)
        {:keys [recipe args] started :cwd} (:input status)
        here (canonical cwd)]
    (when-not (string? recipe)
      (throw (ex-info (str "Durable run " id " was not started by cj run") {:kind :invalid-input :id id})))
    (when (not= started here)
      (throw (ex-info (str "Durable run " id " started in " started "; run cj resume there")
                      {:kind :wrong-directory :id id :cwd started})))
    (if (= :completed (:status status))
      (let [value (stored (:value status))]
        (binding [*out* *err*]
          (println "cj: durable run" id "already completed;"
                   (cond (printed? value) "its recipe printed its own output when it ran, so cj prints nothing"
                         (some? value) "this is its result"
                         :else "it stored no result, since its result was nil or not plain EDN")))
        value)
      (let [entry (or (skills/find-entry (skills/discover here :recipes) recipe)
                      (throw (ex-info (str "No recipe named " (pr-str recipe)) {:kind :not-found :id id :hint "cj run"})))]
        (execute! root id here entry args (recipes/recipe-main entry args))))))

(defn- find-gate
  "The path of the pending gate of status that gate names: its path in EDN
  ([:merge]), or the last key of its path (:merge) when one pending gate has it."
  [status gate]
  (let [v (try (edn/read-string gate) (catch Exception _ ::unreadable))
        pending (map :gate (pending-gates status))
        matches (filter #(if (vector? v) (= v %) (= v (peek %))) pending)]
    (case (count matches)
      1 (first matches)
      0 (throw (ex-info (str "Durable run " (:id status) " has no pending gate " gate)
                        {:kind :not-found :id (:id status) :pending (vec pending)}))
      (throw (ex-info (str "More than one pending gate ends in " gate "; give its path")
                      {:kind :invalid-input :id (:id status) :pending (vec matches)})))))

(defn respond!
  "cj respond ID GATE CHOICE: answer a pending gate of the durable run id under
  root (clajent.durable/respond!). gate is the gate's path as cj runs prints
  it, such as [:merge], or the last key of the path, :merge, when one pending
  gate has it. Returns {:id :gate :choice :hint}; cj resume ID continues the
  run."
  [{:keys [root id]} gate choice]
  (let [path (find-gate (status! root id) gate)]
    (if (durable/respond! {:root root :id id} path choice)
      {:id id :gate path :choice choice :hint (str "cj resume " id)}
      (throw (ex-info (str "Gate " (pr-str path) " of durable run " id " is already answered")
                      {:kind :invalid-input :id id :gate path})))))
