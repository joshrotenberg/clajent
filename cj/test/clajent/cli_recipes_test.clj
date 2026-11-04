(ns clajent.cli-recipes-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [recipe! recipe-entry skill!]]
            [clajent.cli.recipes :as recipes]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest parses-frontmatter
  (is (= {:name "x" :description "Does a thing: well"}
         (skills/parse-frontmatter "---\nname: x\ndescription: \"Does a thing: well\"\n---\nbody")))
  (is (= {} (skills/parse-frontmatter "# no frontmatter"))))

(deftest layers-resolve-per-kind
  (with-directory
    (fn [dir]
      (let [roots [[:built-in (io/file dir "built-in")] [:user (io/file dir "user")]
                   [:project (io/file dir "project")] [:missing (io/file dir "missing")]]
            active #(skills/winners (skills/all-entries % roots))]
        (skill! (str dir "/built-in") "shared" "built-in doc")
        (skill! (str dir "/built-in") "only-built-in" "kept")
        (skill! (str dir "/user") "shared" "user doc")
        (recipe! (str dir "/built-in") "shared" "(ns t.shared-a \"Built-in.\")\n(defn -main [& _] :built-in)")
        (recipe! (str dir "/project") "shared" "(ns t.shared-c \"Project.\\nMore detail.\")\n(defn -main [& _] :project)")
        (recipe! (str dir "/project") "no-doc" "(ns t.no-doc)\n(defn -main [& _] 1)")
        (write! (str dir "/project") "recipes/notes.txt" "not a recipe")
        (.mkdirs (io/file dir "project" "skills" "empty"))
        (testing "skills: user beats built-in; a directory without SKILL.md is ignored"
          (is (= [["only-built-in" :built-in "kept"] ["shared" :user "user doc"]]
                 (mapv (juxt :name :layer :description) (active :skills)))))
        (testing "recipes: project beats built-in, independent of skills; description is the first docstring line"
          (is (= [["no-doc" :project nil] ["shared" :project "Project."]]
                 (mapv (juxt :name :layer :description) (active :recipes))))
          (is (= :project (recipes/run-recipe (skills/find-entry (active :recipes) "shared") []))))
        (testing "--all shows shadowed entries"
          (is (= [["shared" :built-in false :project] ["shared" :project true nil]]
                 (->> (skills/with-shadowing (skills/all-entries :recipes roots))
                      (filter #(= "shared" (:name %)))
                      (mapv (juxt :name :layer :active? :shadowed-by))))))
        (is (not-any? #(contains? % :mismatch?) (concat (active :skills) (active :recipes))))))))

(def specs
  [{:name :pr :type :int :positional true :required true :doc "PR number"}
   {:name :provider :type :keyword :default :claude}
   {:name :repo :type :string}
   {:name :dry-run :type :boolean}
   {:name :tag :type :string :positional true}])

(deftest parses-recipe-args
  (testing "types, defaults, positionals and flags"
    (is (= {:pr 42 :provider :claude} (recipes/parse-args specs ["42"])))
    (is (= {:pr 42 :provider :codex :repo "o/r" :dry-run true :tag "x"}
           (recipes/parse-args specs ["42" "--provider" "codex" "x" "--repo=o/r" "--dry-run"])))
    (is (= {:pr 7 :provider :codex} (recipes/parse-args specs ["--pr" "7" "--provider" ":codex"])))
    (is (= {:pr 7 :provider :claude :dry-run false} (recipes/parse-args specs ["7" "--dry-run=false"]))))
  (testing "errors name the argument"
    (doseq [[args argument] [[[] :pr]
                             [["x"] :pr]
                             [["1" "--repo"] :repo]
                             [["1" "--nope"] "--nope"]
                             [["1" "a" "b"] "b"]
                             [["1" "--dry-run=maybe"] :dry-run]
                             [["1" "--provider="] :provider]]]
      (let [data (error-data #(recipes/parse-args specs args))]
        (is (= {:kind :invalid-input :argument argument} (select-keys data [:kind :argument])) (pr-str args)))))
  (testing "an argument given twice is an error"
    (let [specs [{:name :pr :type :int :positional true :required true}
                 {:name :repo :type :string}]]
      (is (= :pr (:argument (error-data #(recipes/parse-args specs ["42" "--pr" "43"])))))
      (is (= :repo (:argument (error-data #(recipes/parse-args specs ["42" "--repo" "a" "--repo=b"])))))
      (is (= :invalid-input (:kind (error-data #(recipes/parse-args specs ["--pr" "43" "42"])))))))
  (testing ":number arguments parse as doubles"
    (let [specs [{:name :budget-usd :type :number}]]
      (is (= {:budget-usd 2.0} (recipes/parse-args specs ["--budget-usd" "2"])))
      (is (= {:budget-usd 0.5} (recipes/parse-args specs ["--budget-usd=.5"])))
      (doseq [bad ["x" "NaN" "Infinity" "1e400" "-1e400" "0x10" ""]]
        (is (= :budget-usd (:argument (error-data #(recipes/parse-args specs ["--budget-usd" bad])))) bad))))
  (testing "a :rest positional collects the remaining positionals"
    (let [specs [{:name :issue :type :int :positional true :required true :rest true}
                 {:name :concurrency :type :int :default 2}]]
      (is (= {:issue [1 2 3] :concurrency 2} (recipes/parse-args specs ["1" "2" "--issue" "3"])))
      (is (= {:issue [4] :concurrency 3} (recipes/parse-args specs ["4" "--concurrency" "3"])))
      (is (= :issue (:argument (error-data #(recipes/parse-args specs ["--concurrency" "3"])))))
      (is (= :issue (:argument (error-data #(recipes/parse-args specs ["1" "x"])))))
      (is (str/includes? (with-out-str (cli/dispatch ["doc" "work-issues"])) "Usage: cj run work-issues [ISSUE...]")))))

(deftest runs-recipes-by-arity
  (with-directory
    (fn [dir]
      (recipe! dir "raw" "(ns t.raw \"Raw strings.\")\n(defn -main [& args] {:args (vec args)})")
      (recipe! dir "typed" (str "(ns t.typed \"Typed.\" {:cj/args [{:name :n :type :int :positional true :required true}"
                                " {:name :loud :type :boolean}]})\n(defn -main [opts] {:opts opts})"))
      (recipe! dir "unloadable" (str "(ns t.unloadable \"Never loaded on bad args.\" {:cj/args [{:name :n :type :int :required true}]})\n"
                                     "(throw (ex-info \"loaded\" {:kind :loaded}))"))
      (recipe! dir "bad" "(def x 1)")
      (recipe! dir "bad-spec" "(ns t.bad-spec {:cj/args [{:name \"n\"}]})")
      (recipe! dir "no-main" "(ns t.no-main \"Nothing.\")")
      (is (= {:args ["1" "two"]} (recipes/run-recipe (recipe-entry dir "raw") ["1" "two"])))
      (is (= {:opts {:n 3 :loud true}} (recipes/run-recipe (recipe-entry dir "typed") ["3" "--loud"])))
      (is (= {:kind :invalid-input :argument :n :hint "cj doc unloadable"}
             (select-keys (error-data #(recipes/run-recipe (recipe-entry dir "unloadable") [])) [:kind :argument :hint]))
          "arguments are checked before the file is loaded")
      (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir "bad") [])))))
      (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir "bad-spec") [])))))
      (is (= :invalid-recipe (:kind (error-data #(recipes/run-recipe (recipe-entry dir "no-main") []))))))))

(deftest documents-a-recipe
  (with-directory
    (fn [dir]
      (recipe! dir "greet" (str "(ns t.greet\n  \"Greet someone.\n\n  Prints nothing else.\"\n"
                                "  {:cj/args [{:name :who :type :string :positional true :required true :doc \"Name\"}\n"
                                "             {:name :times :type :int :default 1 :doc \"Repeats\"}\n"
                                "             {:name :shout :type :boolean}]\n"
                                "   :cj/examples [\"cj run greet ana\"]})\n(defn -main [o] o)"))
      (let [text (recipes/recipe-doc (recipe-entry dir "greet"))]
        (is (str/starts-with? text "greet (project: "))
        (is (str/includes? text "Usage: cj run greet WHO [--times INT] [--shout]"))
        (is (str/includes? text "Greet someone.\n\nPrints nothing else."))
        (is (str/includes? text "  WHO          string   required   Name"))
        (is (str/includes? text "  --times INT  int      default 1  Repeats"))
        (is (str/includes? text "Examples:\n  cj run greet ana"))))))

(deftest built-ins-are-present
  (let [root [[:built-in (skills/source-root)]]
        found-skills (skills/winners (skills/all-entries :skills root))
        found-recipes (skills/winners (skills/all-entries :recipes root))]
    (is (= ["cj" "examples" "run"] (mapv :name found-skills)))
    (is (= ["address-review" "ask" "extract" "fix-ci" "plan-issue" "plan-issues" "prepare-issue" "recall" "research" "review-pr" "ship" "summarize" "triage" "work-issue" "work-issues"] (mapv :name found-recipes)))
    (is (every? :description (concat found-skills found-recipes)))))

(deftest rest-only-on-the-last-positional
  (is (= :invalid-recipe
         (:kind (error-data #(recipes/check-spec! [{:name :a :positional true :rest true} {:name :b :positional true}] "x")))))
  (is (vector? (recipes/check-spec! [{:name :a :positional true} {:name :b :positional true :rest true}] "x"))))

(defn- strict-schema-problems
  "Where a JSON Schema breaks OpenAI's strict structured-output rules: each
  object must set additionalProperties false and list every property in required."
  [schema path]
  (cond
    (map? schema)
    (concat
     (when (= "object" (get schema "type"))
       (concat
        (when-not (false? (get schema "additionalProperties"))
          [{:path path :problem :additional-properties}])
        (when-let [missing (seq (remove (set (get schema "required")) (keys (get schema "properties"))))]
          [{:path path :problem :not-required :properties (vec (sort missing))}])))
     (mapcat (fn [[k v]] (strict-schema-problems v (conj path k))) schema))
    (sequential? schema)
    (mapcat (fn [i v] (strict-schema-problems v (conj path i))) (range) schema)))

(deftest recipe-output-schemas-are-strict
  (let [found (skills/winners (skills/all-entries :recipes [[:built-in (skills/source-root)]]))
        schemas (for [entry found
                      :let [ns-sym (second (skills/ns-form (io/file (:path entry))))
                            _ (recipes/load-recipe! (:path entry))]
                      [sym v] (ns-interns ns-sym)
                      :when (and (str/ends-with? (name sym) "schema") (map? @v))]
                  [(str (:name entry) "/" sym) @v])]
    (is (some #(= "review-pr/schema" (first %)) schemas))
    (is (some #(= "summarize/brief-schema" (first %)) schemas) "every *schema var holding a map is checked")
    (doseq [[recipe-name schema] schemas]
      (is (= [] (vec (strict-schema-problems schema []))) recipe-name))
    (testing "the checker reports what Codex rejects"
      (is (= [{:path [] :problem :additional-properties}
              {:path [] :problem :not-required :properties ["b"]}]
             (vec (strict-schema-problems {"type" "object" "required" ["a"]
                                           "properties" {"a" {"type" "string"} "b" {"type" "string"}}}
                                          [])))))))

(def load-order "The order recipes-require-built-in-recipes' built-ins load in." (atom []))

(deftest recipes-require-built-in-recipes
  (with-directory
    (fn [dir]
      (testing "a project recipe that requires a built-in recipe namespace runs"
        (recipe! (str dir "/.cj") "house-review"
                 (str "(ns cj.project.house-review \"Review with house rules.\"\n"
                      "  (:require [cj.recipes.review-pr :as review-pr] [clojure.string :as str]))\n"
                      "(defn -main [& _]\n"
                      "  [(review-pr/normalize-review {\"findings\" [{\"line\" nil}]})\n"
                      "   (str/includes? (review-pr/prompt {\"title\" \"T\"} {:text \"d\"} \"house rules\") \"Focus: house rules\")])\n"))
        (is (= [{"findings" [{}]} true]
               (recipes/run-recipe (recipe-entry (str dir "/.cj") "house-review") []))))
      (testing "built-ins load before the recipe, after the built-ins they require"
        (let [root (io/file dir "install")
              suffix (str (System/nanoTime))
              base (symbol (str "cj.recipes.cj-test-base-" suffix))
              deeper (symbol (str "cj.recipes.cj-test-deeper-" suffix))]
          (reset! load-order [])
          (write! (.getPath root) (str "recipes/cj-test-deeper-" suffix ".clj")
                  (str "(ns " deeper ")\n(swap! clajent.cli-recipes-test/load-order conj :deeper)\n(defn n [] 20)\n"))
          (write! (.getPath root) (str "recipes/cj-test-base-" suffix ".clj")
                  (str "(ns " base " (:require [" deeper " :as d]))\n"
                       "(swap! clajent.cli-recipes-test/load-order conj :base)\n(defn n [] (inc (d/n)))\n"))
          (recipe! (str dir "/.cj") "uses-base"
                   (str "(ns cj.project.uses-base \"U.\" (:require [" base " :as b] [cj.recipes.cj-test-absent-" suffix "]))\n"
                        "(defn -main [& _] (* 2 (b/n)))\n"))
          (with-redefs [skills/source-root (constantly root)]
            (is (= :error (try (recipes/run-recipe (recipe-entry (str dir "/.cj") "uses-base") [])
                               (catch Exception _ :error)))
                "a cj.recipes.* name with no built-in file is left for require to report")
            (is (= [:deeper :base] @load-order))
            (is (some? (find-ns base)))
            (recipe! (str dir "/.cj") "uses-base"
                     (str "(ns cj.project.uses-base \"U.\" (:require [" base " :as b]))\n"
                          "(defn -main [& _] (* 2 (b/n)))\n"))
            (is (= 42 (recipes/run-recipe (recipe-entry (str dir "/.cj") "uses-base") [])))
            (is (= [:deeper :base] @load-order) "loaded built-ins are not loaded again")))))))
