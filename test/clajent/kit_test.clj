(ns clajent.kit-test
  "The kit in kit/: its recipes and profiles agree, and every prompt renders."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.profiles :as profiles]
            [clajent.mcp.recipe :as recipe]))

(def tasks (:tasks (edn/read-string (slurp "kit/bb.edn"))))
(def recipes (into {} (for [[k v] tasks :when (and (map? v) (:agent/recipe v))] [k v])))
(def agents (profiles/parse (slurp "kit/agents.edn")))

(defn- calls
  "Each way recipe r can be called: [label args], one per target (with its
  :with arguments) and one with none, each with every required argument."
  [r]
  (let [required (into {} (for [[k {:keys [require]}] (:args r) :when require] [k "x"]))]
    (cons ["no target" required]
          (for [[t {:keys [with]}] (:targets r) :when (not= t :default)]
            [(name t) (into (assoc required t "x") (map (fn [w] [w "x"]) with))]))))

(deftest recipes-and-profiles
  (is (= '#{review design explain research} (set (keys recipes))))
  (doseq [[n {:keys [doc depends task] r :agent/recipe}] recipes]
    (testing (str n)
      (is (string? doc))
      (is (contains? agents (:profile r)) "its profile is in agents.edn")
      (is (= '[-run-recipe] depends))
      (is (= '(-run-recipe) task))
      (doseq [[label args] (calls r)]
        (testing label
          (let [[op {:keys [prompt profile]}] (recipe/resolve-call r args "/p")]
            (is (= :spawn op))
            (is (contains? agents (keyword profile)) "its profile is in agents.edn")
            (is (not (str/includes? prompt "{{")) "every placeholder is an argument")
            (is (str/includes? prompt "Do not change anything"))))))))

(deftest review-targets
  (let [r (:agent/recipe (get recipes 'review))
        call #(second (recipe/resolve-call r % "/p"))]
    (is (= "review-pr" (:profile (call {:pr "7"}))))
    (is (str/includes? (:prompt (call {:pr "7"})) "repos/{owner}/{repo}/contents/"))
    (is (str/includes? (:prompt (call {:pr "7" :repo "o/r"})) "gh pr view 7 -R o/r"))
    (is (str/includes? (:prompt (call {:pr "7" :repo "o/r"})) "repos/o/r/contents/"))
    (is (= "review" (:profile (call {:commit "abc"}))))
    (is (str/includes? (:prompt (call {})) "git diff BASE...HEAD"))
    (is (str/includes? (:prompt (call {:subject "the plan"})) "the plan"))))

(deftest profiles-stay-read-only
  (doseq [[n p] agents
          provider (profiles/candidates p)
          :let [native-options (:native-options (if (profiles/sectioned? p) (get p provider) p))]]
    (testing (str n " on " (name provider))
      (case provider
        :claude (do (is (= "dontAsk" (:permission-mode native-options)))
                    (is (= [] (:setting-sources native-options))))
        :codex (do (is (= "read-only" (:sandbox native-options)))
                   (is (true? (:ignore-user-config native-options))))))))

(deftest every-recipe-resolves-on-each-of-its-providers
  (doseq [[n {r :agent/recipe}] recipes
          profile (distinct (cons (:profile r) (keep :profile (vals (:targets r)))))
          provider (profiles/candidates (get agents profile))]
    (testing (str n " " (name profile) " on " (name provider))
      (let [resolved (profiles/resolve-assignment agents profile {:prompt "x"} provider)]
        (is (= provider (:provider resolved)))
        (is (map? (:native-options resolved)))
        (is (not (contains? resolved :claude)))
        (is (not (contains? resolved :codex)))))))
