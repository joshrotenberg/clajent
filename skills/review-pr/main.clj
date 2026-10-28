(ns cj.recipes.review-pr
  "Review one PR with one read-only provider turn; return findings as data."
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

(defn- value! [flag more]
  (or (first more) (throw (ex-info (str flag " needs a value") {:kind :invalid-input}))))

(defn parse-args [args]
  (loop [[a & more :as args] args opts {:provider :claude}]
    (cond
      (empty? args) opts
      (= "--provider" a) (recur (rest more) (assoc opts :provider (keyword (value! a more))))
      (= "--repo" a) (recur (rest more) (assoc opts :repo (value! a more)))
      (= "--focus" a) (recur (rest more) (assoc opts :focus (value! a more)))
      (= "--model" a) (recur (rest more) (assoc opts :model (value! a more)))
      (re-matches #"\d+" a) (recur more (assoc opts :pr (parse-long a)))
      :else (throw (ex-info (str "Unexpected argument: " a) {:kind :invalid-input})))))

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

(defn -main [& args]
  (let [{:keys [pr repo provider focus model]} (parse-args args)
        cwd (System/getProperty "user.dir")
        ghopts (cond-> {:cwd cwd} repo (assoc :repo repo))]
    (when-not pr (throw (ex-info "Usage: cj run review-pr NUMBER [--provider claude|codex]" {:kind :invalid-input})))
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
