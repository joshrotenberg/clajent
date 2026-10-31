---
name: examples
description: Short example recipes for common patterns. gh and git as data, a project check, one agent turn with structured output, and fan-out with task/map!.
---

# Example recipes

Each example is a complete `recipes/NAME.clj`. Copy one into `.cj/recipes/`
and change it. `cj skills run` describes the format and `:cj/args`.

## gh and git as data

```clojure
(ns branch-report
  "The current branch, its last commits, and the open PR for it, if any. Read-only."
  {:cj/args [{:name :n :type :int :default 5 :doc "Commits to show"}]}
  (:require [clajent.gh :as gh]
            [clajent.git :as git]))

(defn -main [{:keys [n]}]
  (let [cwd (System/getProperty "user.dir")
        status (git/status cwd)]
    {:branch (:branch status)
     :changes (count (:changes status))
     :commits (mapv #(select-keys % [:short :subject]) (git/log cwd {:n n}))
     :pr (first (filter #(= (get-in status [:branch :head]) (get % "headRefName"))
                        (gh/pr-list {:cwd cwd :fields ["number" "title" "headRefName"]})))}))
```

## A project check

`.cj/recipes/check.clj`. When a project has one, `work-issue`, `work-issues`
and `address-review` tell their turns to run `cj run check`. `clajent.checks`
has the steps; `cj doc clajent.checks` lists them.

```clojure
(ns check
  "Run this project's pre-push checks and return a pass/fail report. Changes nothing."
  {:cj/examples ["cj run check"]}
  (:require [clajent.checks :as checks]))

(defn -main [_]
  (let [root (checks/repo-root (System/getProperty "user.dir"))]
    (checks/run-steps
     [[:test #(checks/command root ["bb" "test"] {:failures checks/clojure-test-failures})]
      [:links #(checks/broken-links root)]
      [:em-dashes #(checks/em-dashes root {:pathspecs ["*.md" "*.clj"]})]
      [:commits #(checks/commit-messages root {:base "origin/main"})]])))
```

It returns `{:ok? :failed :skipped :steps}`, and `cj run` exits 1 when `:ok?`
is false. Every step runs even when an earlier one fails. For a Rust project,
use `checks/cargo-failures` with `["cargo" "test"]`. A step that does not apply
returns `(checks/skipped "why")`.

## One agent turn with structured output

```clojure
(ns summarize-issue
  "Summarize one GitHub issue with one read-only provider turn; print the summary as EDN."
  {:cj/args [{:name :issue :type :int :positional true :required true :doc "Issue number"}
             {:name :provider :type :keyword :default :claude :doc "claude or codex"}]
   :cj/capabilities #{:read}
   :cj/examples ["cj run summarize-issue 12"]}
  (:require [clajent.cli.turn :as turn]
            [clajent.core :as agent]
            [clajent.gh :as gh]))

(def capabilities (turn/declared-capabilities *ns*))

;; Read-only tools for either provider, and this recipe's own turn limit.
(def provider-options (turn/capability-options capabilities {:claude {:max-turns 10}}))

(def schema
  {"type" "object"
   "required" ["summary" "next-step"]
   "properties" {"summary" {"type" "string"} "next-step" {"type" "string"}}})

(defn -main [{:keys [issue provider]}]
  (let [cwd (System/getProperty "user.dir")
        view (gh/issue-view issue {:cwd cwd})
        result (agent/run! {:provider provider :cwd cwd
                            :prompt (str "Summarize this issue and name the next step.\n\n"
                                         (get view "title") "\n\n" (get view "body"))
                            :output-schema schema
                            :provider-options (provider-options provider)})]
    (cond-> {:issue issue :status (:status result) :cost-usd (:cost-usd result)}
      (:data result) (assoc :summary (:data result))
      (:error result) (assoc :error (:error result)))))
```

`:status :completed` means the provider finished the turn; check `:data`
before using it. `clajent.cli.hooks/run!` in place of `agent/run!`, with
`(turn/capability-handlers capabilities)`, also attaches the deny-writes hook
to a Claude turn, as the built-in read-only recipes do.

## Wrap a built-in recipe

A project recipe that runs `review-pr`'s review with the project's rules added
to the prompt, and keeps its schema and output shape. Like `review-pr`, its
turn is hermetic unless the user's `cj.edn` sets `:context {:mode :ambient}`:
`config/turn-context` gives the request's `:context` (house rules and the
project's instruction files), and `config/isolation` the provider options that
go with it. `cj copy review-pr` instead gives a full copy to edit.

```clojure
(ns cj.project.house-review
  "Review one PR with review-pr's read-only turn plus this project's rules; print findings as EDN."
  {:cj/args [{:name :pr :type :int :positional true :required true :doc "PR number"}]
   :cj/tier :strong
   :cj/examples ["cj run house-review 42"]}
  (:require [cj.recipes.review-pr :as review-pr]
            [clajent.cli.config :as config]
            [clajent.cli.hooks :as hooks]
            [clajent.gh :as gh]))

(def rules
  "Also check: every public function has a docstring, and errors are ex-info with a :kind.")

(defn -main [{:keys [pr tier]}]
  (let [cwd (System/getProperty "user.dir")
        {:keys [provider] :as fragment} (config/tier tier {})
        view (gh/pr-view pr {:cwd cwd})
        diff (:out (gh/run ["pr" "diff" (str pr)] {:cwd cwd}))
        _ (review-pr/check-diff! pr diff)
        context (config/turn-context cwd {})
        [result _] (hooks/run! (merge fragment
                                      {:cwd cwd
                                       :prompt (str rules "\n\n" (review-pr/prompt view (review-pr/prepare-diff diff) nil))
                                       :output-schema review-pr/schema
                                       :timeout-ms 900000
                                       :context context
                                       :provider-options (merge (review-pr/provider-options provider)
                                                                (:provider-options
                                                                 (config/isolation provider cwd context false)))})
                               review-pr/turn-handlers)]
    (cond-> {:pr pr :status (:status result) :cost-usd (:cost-usd result)}
      (:data result) (assoc :review (review-pr/normalize-review (:data result)))
      (:error result) (assoc :error (:error result)))))
```

## Fan-out with task/map!

```clojure
(ns issue-titles
  "Fetch several issues concurrently as named tasks; print number and title. Read-only."
  {:cj/args [{:name :concurrency :type :int :default 3 :doc "Issues fetched at once"}]
   :cj/examples ["cj run issue-titles"]}
  (:require [clajent.gh :as gh]
            [clajent.run :as run]
            [clajent.task :as task]))

(defn -main [{:keys [concurrency]}]
  (let [cwd (System/getProperty "user.dir")
        numbers (mapv #(get % "number") (gh/issue-list {:cwd cwd :limit 10 :fields ["number"]}))
        result (run/run! {:name "issue-titles"}
                         (fn [ctx]
                           (task/map! ctx {:concurrency concurrency}
                                      (fn [ctx n]
                                        (task/run! ctx {:key [:issue n]}
                                                   (fn [_] (select-keys (gh/issue-view n {:cwd cwd :fields ["number" "title"]})
                                                                        ["number" "title"]))))
                                      numbers)))]
    (if (= :completed (:status result))
      (:value result)
      (select-keys result [:status :error]))))
```

Replace the `gh/issue-view` call with `task/agent!` to run one provider turn
per item; `:concurrency` bounds how many run at once.
