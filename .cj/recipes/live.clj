(ns cj.project.live
  "Run one opt-in live test group, or list the groups. Spends provider usage when a group is given.

  Groups come from the table in docs/LIVE-TESTS.md. A group's name is its bb
  task after test:live: (common, codex:steer, ...); smoke is test:live itself.
  With no --group, returns the groups with their task, provider and model turns
  and launches nothing.

  With --group, runs bb test:live:GROUP [PROVIDER] from the repository root with
  CLAJENT_LIVE_TESTS=1 set for that process only, and returns its exit status
  and the tail of its output. Raw diagnostics go to work/live-runs/ as the
  group's own docs describe."
  {:cj/args [{:name :group :type :string :doc "Group to run, for example common"}
             {:name :provider :type :string :doc "claude or codex, where the group accepts one"}]
   :cj/examples ["cj run live" "cj run live --group common" "cj run live --group common --provider claude"]}
  (:require [project.checks :as checks]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn groups
  "Rows of the docs/LIVE-TESTS.md group table as {:group :task :alias :provider :turns}."
  [text]
  (vec (for [line (str/split-lines text)
             :let [[_ task alias provider turns]
                   (re-matches #"\|\s*`(test:live[^`]*)`\s*\|\s*`([^`]+)`\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*" line)]
             :when task]
         {:group (if (= "test:live" task) "smoke" (subs task (count "test:live:")))
          :task task :alias alias :provider provider :turns turns})))

(defn -main [{:keys [group provider]}]
  (let [root (checks/repo-root (System/getProperty "user.dir"))
        known (groups (slurp (io/file root "docs" "LIVE-TESTS.md")))]
    (if-not group
      known
      (let [{:keys [task] :as g} (or (some #(when (= group (:group %)) %) known)
                                     (throw (ex-info (str "No live test group named " group)
                                                     {:kind :invalid-input :argument :group
                                                      :groups (mapv :group known)})))
            r (checks/command root (cond-> ["bb" task] provider (conj provider))
                              {:env {"CLAJENT_LIVE_TESTS" "1"}})]
        (merge (select-keys g [:group :task :provider :turns]) r)))))
