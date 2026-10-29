(ns clajent.cli.runs
  "Durable cj runs over clajent.durable: cj run NAME --durable, cj runs,
  cj resume and cj respond.

  A cj run is durable when it is given --durable or the recipe's ns metadata
  has :cj/durable true. Its journal is ROOT/ID/journal.edn (see root and
  clajent.durable/run!), and its :input records the recipe, its argument
  strings and the directory it started in. cj resume ID runs the recipe again
  with those arguments, from that directory, under the same id, so steps that
  completed return their stored values. The recipe's result is printed, not
  journaled.

  A recipe takes part through context, the run's durable context (nil when the
  run is not durable), and step. task/run!, task/map!, task/agent! and
  task/process! on that context are memoized by task path, and
  clajent.durable/gate! on it survives a restart. Code outside steps runs
  again on every resume and must be safe to repeat."
  (:require [clajent.cli.api :as api]
            [clajent.cli.recipes :as recipes]
            [clajent.durable :as durable]
            [clajent.task :as task]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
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

(def ^:dynamic *context* nil)

(defn context
  "The clajent.durable context of the durable cj run the calling recipe runs
  in, or nil when the run is not durable."
  []
  *context*)

(defn step
  "(f) run as the step key of the current durable cj run, so a resumed run
  returns its stored value without calling f; outside a durable run, (f)."
  [key f]
  (if-let [ctx (context)]
    (task/run! ctx {:key key} (fn [_] (f)))
    (f)))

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
  journal record), :gates when some are pending, and :error, the message of
  the last attempt's failure."
  [root status]
  (let [{:keys [recipe args cwd]} (:input status)
        gates (pending-gates status)]
    (cond-> {:id (:id status) :recipe recipe :args args :cwd cwd :status (:status status)
             :started-at (:started-at status)
             :updated-at (:at (peek (durable/journal {:root root :id (:id status)})))}
      (seq gates) (assoc :gates gates)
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

(defn- outcome
  "What cj prints for a durable run's status: value when it completed, its
  summary with a hint when it waits at a gate. Any other status throws with
  the run's :id."
  [root status value]
  (let [id (:id status)]
    (case (:status status)
      :completed value
      :waiting (assoc (summary root status)
                      :hint (str "cj respond " id " GATE CHOICE, then cj resume " id))
      (let [{:keys [message data]} (:error status)]
        (throw (ex-info (if (str/blank? message) (str "Durable run " id " " (name (:status status))) message)
                        (merge {:hint (str "cj resume " id)} data {:id id})))))))

(defn- execute! [root id cwd entry args main]
  (let [value (atom nil)
        status (durable/run! {:name (:name entry) :id id :root root
                              :input {:recipe (:name entry) :args args :cwd cwd}}
                             (fn [ctx] (reset! value (binding [*context* ctx] (main))) nil))]
    (outcome root status @value)))

(defn run-recipe!
  "Run the recipe entry with argument strings args from directory cwd as a new
  durable run under root, after checking args. Prints `cj: durable run ID` on
  stderr before it starts. Returns the recipe's value when the run completes,
  or its summary with :hint when it waits at a gate; throws with :id when it
  fails."
  [{:keys [root cwd entry args]}]
  (let [main (recipes/recipe-main entry args)
        id (new-id root (:name entry))]
    (binding [*out* *err*] (println "cj: durable run" id))
    (execute! root id (canonical cwd) entry (vec args) main)))

(defn resume!
  "cj resume ID: run the durable run id under root again with the recipe and
  arguments it started with, so its completed steps return their stored
  values. cwd must be the directory it started in. Returns as run-recipe!
  does."
  [{:keys [root cwd id]}]
  (let [status (status! root id)
        {:keys [recipe args] started :cwd} (:input status)
        here (canonical cwd)]
    (when-not (string? recipe)
      (throw (ex-info (str "Durable run " id " was not started by cj run") {:kind :invalid-input :id id})))
    (when (not= started here)
      (throw (ex-info (str "Durable run " id " started in " started "; run cj resume there")
                      {:kind :wrong-directory :id id :cwd started})))
    (let [entry (api/find-entry! here :recipes recipe)]
      (execute! root id here entry args (recipes/recipe-main entry args)))))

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
