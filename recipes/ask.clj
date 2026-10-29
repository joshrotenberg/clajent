(ns cj.recipes.ask
  "Answer one question about a directory with one read-only provider turn, citing sources. Changes nothing.

  The smallest built-in recipe, kept short as a template: `cj copy ask --as
  NAME` and change the prompt, schema and arguments. The recipe:

  1. Joins the remaining words into the question.
  2. Runs one turn in --dir (default: the current directory) with the
     provider and model of the recipe's tier, with read-only tools: Claude gets
     Read, Grep and Glob with dontAsk and the deny-writes PreToolUse hook;
     Codex gets the read-only sandbox with never approval (:hooks
     :unsupported). The user's personal provider setup is not loaded.
  3. Asks for structured output (see schema) and returns:

     {:question \"...\" :dir \"/abs/dir\"
      :status :completed :provider :claude :tier :default
      :answer {\"answer\" \"...\"
               \"sources\" [{\"path\" \"src/a.clj\" \"line\" 12 \"quote\" \"...\"}]
               \"confidence\" \"high\"}   ; high, medium or low
      :hooks :attached :usage {...} :cost-usd 0.02}

  The answer is provider output. Check the sources before relying on it."
  {:cj/args [{:name :question :positional true :rest true :required true :doc "The question; remaining words are joined"}
             {:name :dir :type :string :doc "Directory to ask about; default the current directory"}
             {:name :provider :type :keyword :doc "claude or codex; overrides the tier's provider"}
             {:name :model :type :string :doc "Provider model name; overrides the tier's model"}]
   :cj/tier :default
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

;; Read and search only. Tiers may tune the model but not loosen these.
(def provider-options
  {:claude {:tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :max-turns 30}
   :codex {:sandbox "read-only" :approval-policy "never"}})

;; Second guard for Claude: a PreToolUse hook that denies edits and writing Bash.
(def turn-handlers [:deny-writes])

(defn ask!
  "Run the question as one read-only turn in dir and return the result map.
  fragment is the resolved tier."
  [dir question {:keys [fragment tier]}]
  (let [provider (:provider fragment)
        options (merge (:provider-options fragment) (provider-options provider)
                       (config/settings-options provider false))
        [result turn-hooks] (hooks/run! (merge fragment
                                               {:cwd dir
                                                :prompt (prompt question)
                                                :output-schema schema
                                                :timeout-ms 600000
                                                :provider-options options})
                                        turn-handlers)]
    (cond-> {:question question :dir dir
             :status (:status result) :provider provider :tier tier
             :hooks (:hooks turn-hooks)
             :usage (:usage result) :cost-usd (:cost-usd result)}
      (contains? result :data) (assoc :answer (:data result))
      (not (contains? result :data)) (assoc :text (:text result))
      (:error result) (assoc :error (:error result)))))

(defn -main [{:keys [question dir provider model tier]}]
  (let [cwd (System/getProperty "user.dir")
        ;; --dir is relative to where cj ran; library calls get an absolute path.
        dir (.getCanonicalPath (cond (nil? dir) (io/file cwd)
                                     (.isAbsolute (io/file dir)) (io/file dir)
                                     :else (io/file cwd dir)))
        fragment (config/tier tier {:provider provider :model model})]
    (turn/check-provider! (:provider fragment))
    (when-not (.isDirectory (io/file dir))
      (throw (ex-info (str "Not a directory: " dir) {:kind :invalid-input :dir dir})))
    (ask! dir (str/join " " question) {:fragment fragment :tier tier})))
