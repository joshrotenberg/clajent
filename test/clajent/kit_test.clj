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

(deftest recipes-and-profiles
  (is (= '#{review-pr review-diff explain second-opinion research} (set (keys recipes))))
  (doseq [[n {:keys [doc depends task] r :agent/recipe}] recipes]
    (testing (str n)
      (is (string? doc))
      (is (contains? agents (:profile r)) "its profile is in agents.edn")
      (is (= '[-run-recipe] depends))
      (is (= '(-run-recipe) task))
      (let [args (into {} (for [[k {:keys [require]}] (:args r) :when require] [k "x"]))
            [op {:keys [prompt profile]}] (recipe/resolve-call r args "/p")]
        (is (= :spawn op))
        (is (= (name (:profile r)) profile))
        (is (not (str/includes? prompt "{{")) "every placeholder is an argument")))))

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
          provider (profiles/candidates (get agents (:profile r)))]
    (testing (str n " on " (name provider))
      (let [resolved (profiles/resolve-assignment agents (:profile r) {:prompt "x"} provider)]
        (is (= provider (:provider resolved)))
        (is (map? (:native-options resolved)))
        (is (not (contains? resolved :claude)))
        (is (not (contains? resolved :codex)))))))
