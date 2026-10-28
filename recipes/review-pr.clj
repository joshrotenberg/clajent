(ns cj.recipes.review-pr
  "Review one GitHub PR with one read-only provider turn; print findings as EDN.

  Run from a checkout of the repository. The recipe:

  1. Reads the PR (title, body, branches) and its checks with gh.
  2. Reads the diff with gh pr diff (truncated at 200,000 characters).
  3. Runs one turn in the current directory with read-only tools: Claude gets
     Read, Grep and Glob with dontAsk; Codex gets the read-only sandbox with
     never approval.
  4. Asks for structured output and returns:

     {:pr 42 :title \"...\" :checks {:state :pass :counts {...}}
      :status :completed            ; provider status, not a judgment of the review
      :review {\"verdict\" \"approve|comment|request-changes\"
               \"summary\" \"...\"
               \"findings\" [{\"severity\" \"high|medium|low\" \"file\" \"...\" \"line\" 10 \"summary\" \"...\"}]}
      :usage {...} :cost-usd 0.12}

  The review is provider output. Check findings against the code before acting
  on them. Nothing is posted to GitHub; to comment, use gh pr review yourself."
  {:cj/args [{:name :pr :type :int :positional true :required true :doc "PR number"}
             {:name :provider :type :keyword :default :claude :doc "claude or codex"}
             {:name :repo :type :string :doc "OWNER/REPO when not the current repository"}
             {:name :focus :type :string :doc "What the review should focus on"}
             {:name :model :type :string :doc "Provider model name"}]
   :cj/examples ["cj run review-pr 42"
                 "cj run review-pr 42 --provider codex"
                 "cj run review-pr 42 --repo owner/name --focus \"error handling\""]}
  (:require [clajent.core :as agent]
            [clajent.gh :as gh]))

(def schema
  {"type" "object"
   "required" ["verdict" "summary" "findings"]
   "properties"
   {"verdict" {"type" "string" "enum" ["approve" "comment" "request-changes"]}
    "summary" {"type" "string"}
    "findings" {"type" "array"
                "items" {"type" "object"
                         "required" ["severity" "file" "summary"]
                         "properties" {"severity" {"type" "string" "enum" ["high" "medium" "low"]}
                                       "file" {"type" "string"}
                                       "line" {"type" "integer"}
                                       "summary" {"type" "string"}}}}}})

(def provider-options
  {:claude {:tools ["Read" "Grep" "Glob"] :permission-mode "dontAsk" :max-turns 40}
   :codex {:sandbox "read-only" :approval-policy "never"}})

(def max-diff 200000)

(defn- check-provider! [provider]
  (when-not (provider-options provider)
    (throw (ex-info "provider must be claude or codex" {:kind :invalid-input :provider provider}))))

(defn prompt [pr diff focus]
  (str "Review this pull request for correctness bugs, regressions and missing tests. "
       "Report only issues you can point to in the code; read surrounding files when the diff is not enough. "
       "Do not modify anything.\n\n"
       (when focus (str "Focus: " focus "\n\n"))
       "Title: " (get pr "title") "\n"
       "Branch: " (get pr "headRefName") " -> " (get pr "baseRefName") "\n\n"
       "Description:\n" (get pr "body") "\n\n"
       "Diff" (when (> (count diff) max-diff) " (truncated)") ":\n"
       (subs diff 0 (min (count diff) max-diff))))

(defn -main [{:keys [pr repo provider focus model]}]
  (let [cwd (System/getProperty "user.dir")
        ghopts (cond-> {:cwd cwd} repo (assoc :repo repo))]
    (check-provider! provider)
    (let [view (gh/pr-view pr ghopts)
          diff (:out (gh/run (cond-> ["pr" "diff" (str pr)] repo (into ["--repo" repo])) {:cwd cwd}))
          checks (gh/pr-checks pr ghopts)
          result (agent/run! (cond-> {:provider provider :cwd cwd
                                      :prompt (prompt view diff focus)
                                      :output-schema schema
                                      :timeout-ms 900000
                                      :provider-options (provider-options provider)}
                               model (assoc :model model)))]
      (cond-> {:pr pr :title (get view "title") :checks (select-keys checks [:state :counts])
               :status (:status result) :provider provider
               :usage (:usage result) :cost-usd (:cost-usd result)}
        (contains? result :data) (assoc :review (:data result))
        (not (contains? result :data)) (assoc :text (:text result))
        (:error result) (assoc :error (:error result))))))
