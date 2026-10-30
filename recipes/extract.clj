(ns cj.recipes.extract
  "Pull structured fields out of text files with a schema the caller supplies; print one result per file as EDN, or CSV with --csv. Changes nothing.

  The recipe:

  1. Reads the --schema file, a JSON Schema object with properties: JSON when
     its name ends in .json, EDN otherwise, where keywords are read as strings
     ({:type :object :properties {:total {:type :number}}} works). Makes it
     strict, as Codex requires (see strict): every object sets
     additionalProperties false and lists all of its properties in required,
     and a property the schema did not require may also be null.
  2. Reads each FILE (relative to the current directory) as UTF-8 and puts its
     text in the prompt. A file over max-bytes (200,000 bytes) is not read and
     not cut: its result has :status :too-large. A FILE that is not a file
     stops the recipe before any turn.
  3. Runs one structured turn per file, --concurrency at a time (default 2),
     through clajent.task/map!, in the current directory, with the provider
     and model of the recipe's tier. The turn needs no tools: Claude gets none
     (:tools []) with dontAsk and the deny-writes PreToolUse hook; Codex gets
     the read-only sandbox with never approval and the git repository check
     skipped (:hooks :unsupported). Turns are hermetic unless --ambient (see
     cj doc work-issue); --user-settings, or :recipes extract
     {:user-settings true} in the user's ~/.config/cj/cj.edn, loads the user's
     provider settings. --budget-usd N, or :budget-usd under :recipes extract
     or on the tier in the user's cj.edn, caps the spend of all the turns
     together; a file whose turn would start after it is spent fails with
     :error {:kind :budget}.
  4. Checks each turn's data with a work contract (see contract and cj doc
     clajent.work/check): data that matches the strict schema is accepted;
     anything else is rejected with the problems found. The check covers type,
     enum, properties, required, additionalProperties false, items and anyOf;
     other schema keywords are not checked. Returns:

     {:results [{:file \"notes/a.txt\" :status :accepted
                 :data {\"name\" \"...\" \"total\" 12.5}
                 :provider :claude :hooks :attached :denied {:count 0 :last nil}
                 :cost-usd 0.01}
                {:file \"notes/b.txt\" :status :rejected
                 :data {...}                ; when the turn returned data
                 :problems [{:path [\"total\"] :problem \"expected number or null\"}]}
                {:file \"big.txt\" :status :too-large :bytes 250000 :limit 200000}
                {:file \"c.txt\" :status :failed :error {:kind :timeout}}]
      :schema {...}                   ; the strict schema the turns were given
      :provider :claude :tier :default
      :context {:mode :hermetic ...}  ; what the turns were given, as in work-issue
      :cost-usd 0.02
      :budget {:limit 1M :spent 0.02M}  ; only with a budget; BigDecimal
      :warnings [\"notes/b.txt: rejected ...\"]}

     Results are in FILE order. A turn that fails, or throws, does not stop
     the others.

  --csv prints CSV instead: a header row of file, status and the schema's
  top-level properties (in its required order, then the others), and one row
  per file. Only accepted rows have values; an object or array value is JSON
  text. Run without --csv to see why a row has none.

  The data is provider output. Check it before relying on it."
  {:cj/args [{:name :file :positional true :rest true :required true :doc "Text files to extract from"}
             {:name :schema :type :string :required true :doc "JSON Schema object for the fields, as .json or EDN"}
             {:name :csv :type :boolean :doc "Print CSV, one row per file and one column per top-level property"}
             {:name :concurrency :type :int :default 2 :doc "Turns run at once"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :user-settings :type :boolean :doc "Load the user's personal Claude settings or Codex config in the turns"}
             {:name :ambient :type :boolean :doc "Run the turns with the machine's ambient context instead of hermetic"}
             {:name :budget-usd :type :number :doc "Spend cap in US dollars for all the turns together"}]
   :cj/tier :default
   :cj/examples ["cj run extract notes/*.txt --schema contact.json"
                 "cj run extract invoices/*.txt --schema invoice.edn --csv > invoices.csv"
                 "cj run extract a.txt b.txt --schema s.json --concurrency 4 --budget-usd 1"
                 "cj run extract call.txt --schema s.edn --provider codex"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clajent.run :as run]
            [clajent.task :as task]
            [clajent.work :as work]
            [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def max-bytes "Largest file, in bytes, whose text goes in a prompt." 200000)
(def max-problems "Most problems a rejected result lists." 20)
(def max-concurrency "task/map!'s limit." 256)

(defn prompt
  "The prompt for one document: file as given and its text."
  [file text]
  (str "Extract the fields of the output schema from the document below. "
       "Use only what the document states; do not guess or invent values. "
       "When the document does not give a field and the schema allows null, use null. "
       "The document is all you need; do not read other files or modify anything.\n\n"
       "Document: " file "\n\n"
       "<document>\n" text "\n</document>"))

;; No tools: the document is in the prompt. Tiers may tune the model but not
;; loosen these. Codex's sandbox is read-only, so skipping its git repository
;; check is safe.
(def provider-options
  {:claude {:tools [] :permission-mode "dontAsk" :max-turns 3}
   :codex {:sandbox "read-only" :approval-policy "never" :skip-git-repo-check true}})

;; Second guard for Claude: a PreToolUse hook that denies edits and writing Bash.
(def turn-handlers [:deny-writes])

;; Schema

(defn- add [xs x] (if (some #(= x %) xs) (vec xs) (conj (vec xs) x)))

(defn- object? [s]
  (let [t (get s "type")]
    (or (map? (get s "properties")) (= "object" t) (and (sequential? t) (some #{"object"} t)))))

(defn- nullable
  "s allowing null too: \"null\" added to its type, nil to its enum, or
  {\"type\" \"null\"} to its anyOf when it has no type."
  [s]
  (let [t (get s "type")]
    (cond-> s
      (string? t) (assoc "type" (if (= "null" t) t [t "null"]))
      (sequential? t) (update "type" add "null")
      (sequential? (get s "enum")) (update "enum" add nil)
      (and (nil? t) (sequential? (get s "anyOf"))) (update "anyOf" add {"type" "null"}))))

(defn strict
  "schema in the strict form Codex requires: every object schema sets
  additionalProperties false and lists all of its properties in required,
  first those it required, in its order, then the others. A property it did
  not require becomes nullable, so the turn can say a document lacks it.
  Applies to nested properties, items, anyOf, $defs and definitions."
  [schema]
  (letfn [(at [s k f] (if (contains? s k) (update s k f) s))
          (each [xs] (if (sequential? xs) (mapv strict-1 xs) xs))
          (by-name [m] (if (map? m) (reduce-kv (fn [acc k v] (assoc acc k (strict-1 v))) m m) m))
          (strict-1 [s]
            (if-not (map? s)
              s
              (let [s (-> s
                          (at "items" strict-1)
                          (at "anyOf" each)
                          (at "$defs" by-name)
                          (at "definitions" by-name))]
                (if-not (object? s)
                  s
                  (let [props (let [p (get s "properties")] (if (map? p) p {}))
                        required (vec (distinct (filter #(contains? props %) (get s "required"))))
                        names (into required (remove (set required) (keys props)))]
                    (assoc s
                           "additionalProperties" false
                           "required" names
                           "properties" (reduce-kv (fn [acc k v]
                                                     (assoc acc k (cond-> (strict-1 v)
                                                                    (and (map? v) (not (some #{k} required))) nullable)))
                                                   props props)))))))]
    (strict-1 schema)))

(defn- invalid-schema! [path message]
  (throw (ex-info (str "--schema " path ": " message)
                  {:kind :invalid-input :argument :schema :file path})))

(defn read-schema
  "The JSON Schema in path (relative to cwd, or absolute): JSON when the name
  ends in .json, else EDN with keywords read as strings. Throws :invalid-input
  unless it is an object schema with at least one property."
  [cwd path]
  (let [f (if (.isAbsolute (io/file path)) (io/file path) (io/file cwd path))
        _ (when-not (.isFile f) (invalid-schema! path "not a file"))
        text (slurp f :encoding "UTF-8")
        schema (try
                 (if (str/ends-with? (str/lower-case path) ".json")
                   (json/read-str text)
                   (walk/postwalk #(if (keyword? %) (subs (str %) 1) %) (edn/read-string text)))
                 (catch Exception e
                   (invalid-schema! path (str "cannot be read: " (ex-message e)))))
        props (when (map? schema) (get schema "properties"))]
    (when-not (and (map? schema) (= "object" (get schema "type")))
      (invalid-schema! path "expected a JSON Schema object with \"type\" \"object\""))
    (when-not (and (map? props) (seq props) (every? string? (keys props)))
      (invalid-schema! path "expected \"properties\" naming at least one field"))
    schema))

;; Work contract

(defn- whole? [v]
  (or (integer? v)
      (and (decimal? v) (<= (.scale (.stripTrailingZeros ^BigDecimal v)) 0))
      (and (double? v) (Double/isFinite v) (== v (Math/rint v)))))

(defn- type-ok? [t v]
  (case t
    "object" (map? v)
    "array" (sequential? v)
    "string" (string? v)
    "integer" (whole? v)
    "number" (number? v)
    "boolean" (boolean? v)
    "null" (nil? v)
    true))

(defn- same? [a b] (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn- mismatches [schema v path]
  (if-not (map? schema)
    []
    (let [t (get schema "type")
          types (cond (string? t) [t] (sequential? t) t)
          props (let [p (get schema "properties")] (if (map? p) p {}))
          items (get schema "items")]
      (cond
        (and (sequential? (get schema "anyOf"))
             (not-any? #(empty? (mismatches % v path)) (get schema "anyOf")))
        [{:path path :problem "matches none of anyOf"}]

        (and types (not-any? #(type-ok? % v) types))
        [{:path path :problem (str "expected " (str/join " or " types))}]

        (and (sequential? (get schema "enum")) (not-any? #(same? % v) (get schema "enum")))
        [{:path path :problem (str "expected one of " (pr-str (get schema "enum")))}]

        (map? v)
        (concat (for [k (get schema "required") :when (not (contains? v k))]
                  {:path (conj path k) :problem "missing"})
                (when (false? (get schema "additionalProperties"))
                  (for [k (keys v) :when (not (contains? props k))]
                    {:path (conj path k) :problem "not in the schema"}))
                (mapcat (fn [[k s]] (when (contains? v k) (mismatches s (get v k) (conj path k)))) props))

        (and (sequential? v) (map? items))
        (mapcat (fn [i x] (mismatches items x (conj path i))) (range) v)

        :else []))))

(defn problems
  "Where data does not match schema, as up to max-problems
  {:path [...] :problem \"...\"} maps, or nil when it matches. See the ns
  docstring for the keywords checked."
  [schema data]
  (not-empty (vec (take max-problems (mismatches schema data [])))))

(defn contract
  "The work contract for one document under schema, the strict schema: input
  is {:file :text}; data passes when problems finds none."
  [schema]
  {:id :extract/fields
   :prompt (fn [{:keys [file text]}] (prompt file text))
   :output {:json-schema schema
            :check #(problems schema %)}})

;; Files

(defn document
  "file, as given, resolved against cwd: {:file :path :bytes}. Throws
  :invalid-input when it is not a file."
  [cwd file]
  (let [f (if (.isAbsolute (io/file file)) (io/file file) (io/file cwd file))]
    (when-not (.isFile f)
      (throw (ex-info (str "Not a file: " file) {:kind :invalid-input :argument :file :file file})))
    {:file file :path (.getPath f) :bytes (.length f)}))

(defn- error-data [^Throwable e]
  (cond-> {:class (.getName (class e)) :message (or (ex-message e) "")}
    (ex-data e) (assoc :data (ex-data e))))

(defn extract-one!
  "One document's result: :too-large without a turn when it is over
  max-bytes, :failed when the budget is spent or the turn does not complete
  or throws, else :accepted or :rejected by the contract's check."
  [cwd schema {:keys [fragment context user-settings budget]} {:keys [file path bytes]}]
  (let [provider (:provider fragment)]
    (try
      (cond
        (< max-bytes bytes)
        {:file file :status :too-large :bytes bytes :limit max-bytes}

        (turn/exhausted? budget)
        {:file file :status :failed :error (turn/budget-error budget)}

        :else
        (let [work (contract schema)
              input {:file file :text (slurp path :encoding "UTF-8")}
              options (merge (:provider-options fragment) (provider-options provider)
                             (:provider-options (config/isolation provider cwd context user-settings))
                             (turn/budget-options provider budget))
              request (work/prepare work input (merge fragment {:cwd cwd :timeout-ms 600000 :context context
                                                                :provider-options options}))
              [result turn-hooks] (hooks/run! request turn-handlers)
              _ (turn/spend! budget result)
              verdict (work/check work input result)
              ;; :not-evaluated: the turn did not complete. :error: the check threw.
              status (case (:status verdict) :accepted :accepted :not-evaluated :failed :rejected)]
          (cond-> {:file file :status status :provider provider :hooks (:hooks turn-hooks)
                   :cost-usd (:cost-usd result)}
            (and (not= :failed status) (contains? result :data)) (assoc :data (:data result))
            (= :rejected status) (assoc :problems (or (some :problems (:checks verdict)) (:error verdict)))
            (not (contains? result :data)) (assoc :text (:text result))
            (:error result) (assoc :error (:error result))
            (:hooks-reason turn-hooks) (assoc :hooks-reason (:hooks-reason turn-hooks))
            (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
            (:context result) (assoc :context (:context result)))))
      (catch Throwable e
        {:file file :status :failed :provider provider :error (error-data e)}))))

(defn- warning [{:keys [file status bytes problems error]}]
  (str file ": "
       (case status
         :too-large (str "not read, " bytes " bytes is over the limit of " max-bytes)
         :rejected (str "rejected, " (pr-str problems))
         :failed (cond
                   (= :budget (:kind error)) "not run, the budget was spent"
                   (:class error) (str "the turn threw " (:class error)
                                       (when-not (str/blank? (:message error)) (str ": " (:message error))))
                   :else (str "the turn failed" (when (keyword? (:kind error)) (str " (" (name (:kind error)) ")")))))))

(defn extract!
  "Results for docs (document maps) under schema, the strict schema, in order,
  concurrency turns at a time; the result map of the ns docstring."
  [cwd schema docs {:keys [concurrency fragment tier budget] :as opts}]
  (let [record (run/run! {:name "extract" :input (mapv :file docs)}
                         #(task/map! % {:concurrency concurrency}
                                     (fn [_ doc] (extract-one! cwd schema opts doc))
                                     docs))
        _ (when-not (= :completed (:status record))
            (throw (ex-info "extract run did not complete"
                            {:kind :run-failed :run (select-keys record [:status :error])})))
        results (:value record)
        context (some :context results)]
    (turn/with-budget
     (cond-> {:results (mapv #(dissoc % :context) results)
              :schema schema
              :provider (:provider fragment) :tier tier
              :cost-usd (reduce + 0 (keep :cost-usd results))
              :warnings (mapv warning (remove #(= :accepted (:status %)) results))}
       context (assoc :context context))
     budget [(:provider fragment)])))

;; CSV

(defn- csv-cell [v]
  (let [s (cond (nil? v) ""
                (string? v) v
                (or (map? v) (sequential? v)) (json/write-str v)
                :else (str v))]
    (if (re-find #"[\",\r\n]" s) (str "\"" (str/replace s "\"" "\"\"") "\"") s)))

(defn csv
  "results as CSV text: a header row of file, status and the strict schema's
  top-level properties in its required order, then one row per result, with
  values only for accepted results."
  [schema results]
  (let [columns (get schema "required")]
    (apply str (for [row (cons (concat ["file" "status"] columns)
                               (for [{:keys [file status data]} results
                                     :let [data (when (= :accepted status) data)]]
                                 (concat [file (name status)] (map #(get data %) columns))))]
                 (str (str/join "," (map csv-cell row)) "\n")))))

(defn -main [{:keys [file schema concurrency provider model tier user-settings ambient budget-usd] csv? :csv
              :or {concurrency 2}}]
  (when-not (<= 1 concurrency max-concurrency)
    (throw (ex-info (str "--concurrency must be from 1 to " max-concurrency)
                    {:kind :invalid-input :argument :concurrency})))
  (let [cwd (System/getProperty "user.dir")
        fragment (config/tier tier {:provider provider :model model})]
    (turn/check-provider! (:provider fragment))
    (let [schema (strict (read-schema cwd schema))
          docs (mapv #(document cwd %) file)
          user-settings (config/user-settings? "extract" user-settings)
          result (extract! cwd schema docs
                           {:concurrency concurrency :fragment fragment :tier tier
                            :user-settings user-settings
                            :context (config/turn-context cwd {:ambient ambient :user-settings user-settings})
                            :budget (turn/budget (config/budget-usd "extract" tier budget-usd))})]
      (if csv?
        (print (csv schema (:results result)))
        result))))
