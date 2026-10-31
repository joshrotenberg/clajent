(ns cj.recipes.ask
  "Answer one question about a directory with one read-only provider turn, citing sources. Changes nothing.

  The smallest built-in recipe, kept short as a template: `cj copy ask --as
  NAME` and change the prompt, schema and arguments. The recipe:

  1. Joins the remaining words into the question.
  2. Runs one turn in --dir (default: the current directory) with the
     provider and model of the recipe's tier, with the #{:read} capabilities
     (see cj doc clajent.cli.turn/capability-table): Claude gets Read, Grep
     and Glob with dontAsk, no MCP servers and the deny-writes PreToolUse
     hook; Codex gets the read-only sandbox with never approval, no web
     search, connectors or sub-agents, and the git repository check skipped,
     so --dir need not be a checkout (:hooks :unsupported). The turn is
     hermetic unless --ambient (see cj doc work-issue), with the instruction
     files of --dir. The tier comes from the cj config of the current
     directory, not --dir.

     A Claude turn gets 30 turns. --max-turns N, or :recipes ask {:max-turns
     N} in a user or project cj.edn (the current directory's), sets another
     limit from 3 to 200; Codex has no turn limit. A turn that reaches it
     fails with error kind :max-turns, keeps its last text as :text, and the
     result has a :hint naming both settings.
  3. Asks for structured output (see schema) and returns:

     {:question \"...\" :dir \"/abs/dir\"
      :status :completed :provider :claude :tier :default
      :answer {\"answer\" \"...\"
               \"sources\" [{\"path\" \"src/a.clj\" \"line\" 12 \"quote\" \"...\"}]
               \"confidence\" \"high\"}   ; high, medium or low
      :hooks :attached              ; :unsupported for Codex
      :denied {:count 0 :last nil}  ; writes the hook denied
      :context {:mode :hermetic ... :capabilities #{:read}}  ; what the turn was given
      :usage {...} :cost-usd 0.02}

     Without structured data the result has :text instead of :answer, and
     :error when the turn failed. :hooks-reason says why hooks were :skipped.

  The answer is provider output. Check the sources before relying on it."
  {:cj/args [{:name :question :positional true :rest true :required true :doc "The question; remaining words are joined"}
             {:name :dir :type :string :doc "Directory to ask about; default the current directory. The tier still comes from the current directory's config"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}
             {:name :ambient :type :boolean :doc "Run the turn with the machine's ambient context instead of hermetic"}
             {:name :max-turns :type :int :doc "Most turns for a Claude turn, from 3 to 200; default 30"}]
   :cj/tier :default
   :cj/capabilities #{:read}
   :cj/examples ["cj run ask where are recipe arguments parsed"
                 "cj run ask what does the deny-writes hook block --dir ../other"
                 "cj run ask how are tiers resolved --provider codex"]}
  (:require [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.cli.turn :as turn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

;; Strict form, as Codex requires: every object sets additionalProperties
;; false and lists all of its properties in required.
(def schema
  {"type" "object"
   "additionalProperties" false
   "required" ["answer" "sources" "confidence"]
   "properties"
   {"answer" {"type" "string"}
    "sources" {"type" "array"
               "items" {"type" "object"
                        "additionalProperties" false
                        "required" ["path" "line" "quote"]
                        "properties" {"path" {"type" "string"}
                                      "line" {"type" "integer"}
                                      "quote" {"type" "string"}}}}
    "confidence" {"type" "string" "enum" ["high" "medium" "low"]}}})

(defn prompt [question]
  (str "Answer this question about the files in the current directory. "
       "Read and search the files you need; do not modify anything.\n\n"
       "Return:\n"
       "- answer: the answer in a few sentences.\n"
       "- sources: the passages the answer rests on, each with a path relative to the "
       "current directory, the 1-based line number, and a short exact quote of that line.\n"
       "- confidence: high, medium or low.\n\n"
       "Question: " question))

(def capabilities "What the turn may do (see clajent.cli.turn/capability-table)."
  (turn/declared-capabilities *ns*))

;; Tiers may tune the model but not loosen these.
(def provider-options (turn/capability-options capabilities {:claude {:max-turns 30}}))

(defn ask!
  "Run the question as one read-only turn in dir and return the result map.
  fragment is the resolved tier; ambient is --ambient; max-turns is nil or
  config/max-turns."
  [dir question {:keys [fragment tier ambient max-turns]}]
  (let [provider (:provider fragment)
        context (config/turn-context dir {:ambient ambient})
        options (turn/merge-options (:provider-options fragment) (provider-options provider)
                                    (turn/max-turns-options provider max-turns)
                                    (:provider-options (config/isolation provider dir context false)))
        [result turn-hooks] (hooks/run! (merge fragment
                                               {:cwd dir
                                                :prompt (prompt question)
                                                :output-schema schema
                                                :timeout-ms 600000
                                                :context context
                                                :provider-options options})
                                        (turn/capability-handlers capabilities))
        hint (turn/max-turns-hint "ask" [result])]
    (cond-> {:question question :dir dir
             :status (:status result) :provider provider :tier tier
             :hooks (:hooks turn-hooks)
             :usage (:usage result) :cost-usd (:cost-usd result)}
      (:hooks-reason turn-hooks) (assoc :hooks-reason (:hooks-reason turn-hooks))
      (:denied turn-hooks) (assoc :denied (:denied turn-hooks))
      (:hook-events turn-hooks) (assoc :hook-events (:hook-events turn-hooks))
      (:context result) (assoc :context (assoc (:context result) :capabilities capabilities))
      (contains? result :data) (assoc :answer (:data result))
      (not (contains? result :data)) (assoc :text (:text result))
      (:error result) (assoc :error (:error result))
      hint (assoc :hint hint))))

(defn -main [{:keys [question dir provider model tier ambient max-turns]}]
  (let [cwd (System/getProperty "user.dir")
        ;; --dir is relative to where cj ran; library calls get an absolute path.
        dir (.getCanonicalPath (cond (nil? dir) (io/file cwd)
                                     (.isAbsolute (io/file dir)) (io/file dir)
                                     :else (io/file cwd dir)))
        fragment (config/tier tier {:provider provider :model model})
        max-turns (config/max-turns "ask" max-turns)]
    (turn/check-provider! (:provider fragment))
    (when-not (.isDirectory (io/file dir))
      (throw (ex-info (str "Not a directory: " dir) {:kind :invalid-input :dir dir})))
    (ask! dir (str/join " " question) {:fragment fragment :tier tier :ambient ambient :max-turns max-turns})))
