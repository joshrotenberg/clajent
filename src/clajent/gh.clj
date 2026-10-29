(ns clajent.gh
  "GitHub as plain data over the authenticated gh CLI, extracted from Babagent.
  Calls require explicit :cwd and accept :binary/:env. JSON keys stay strings;
  local check-summary keys are keywords. No configuration registry or task runner."
  (:require [clajent.internal.strict-json :as json]
            [clajent.internal.tools :as tools]
            [clojure.string :as str]))

(defn parse
  "Decode one JSON document with exact string keys; an empty HTTP body is nil."
  [text] (when-not (str/blank? text) (json/read-document text)))

(defn- try-parse [text]
  (try {:value (parse text)} (catch Exception _ nil)))

(defn run
  "Run explicit gh argv and return {:exit :out :err}. Options: required :cwd,
  optional :binary/:env/:ok-exits (default #{0}). Native auth stays with gh.
  Raw argv may perform mutations. No retry, timeout or output bound is added."
  [args options]
  (try (tools/run "gh" (vec args) options)
       (catch clojure.lang.ExceptionInfo error
         (let [facts (ex-data error) body (try-parse (:stdout facts))]
           (if (= :command-failed (:kind facts))
             (throw (ex-info (ex-message error)
                             (cond-> facts body (assoc :body (:value body))) error))
             (throw error))))))

(defn- options! [options allowed]
  (tools/options! options (into (disj tools/execution-keys :ok-exits) allowed))
  (when (contains? options :repo) (tools/operand! (:repo options) :repo))
  (select-keys options [:cwd :binary :env]))

(defn- merge-page [a b]
  (cond (and (map? a) (map? b)) (merge-with merge-page a b)
        (and (vector? a) (vector? b)) (into a b)
        :else b))

(defn combine-pages
  "Combine gh's slurped pages: arrays concatenate, maps merge recursively and
  later scalars win. This is a convenience projection, not a new API response."
  [pages]
  (when-not (vector? pages) (tools/invalid! "Expected a vector of pages" {}))
  (when (seq pages) (reduce merge-page pages)))

(defn api
  "Call any gh API endpoint. Required :cwd; :repo supplies GH_REPO placeholders.
  :fields (-F) uses gh typing, placeholders and @file reads; use :raw-fields (-f)
  for literal text. Both are vectors of key=value strings. Fields select
  POST natively unless :method is supplied. :paginate combines every page.
  This raw API can mutate GitHub; callers choose the method and own the effects."
  [endpoint {:keys [method fields raw-fields paginate repo] :as options}]
  (tools/operand! endpoint :endpoint)
  (let [execution (options! options #{:method :fields :raw-fields :paginate :repo})]
    (when (and (contains? execution :env) (not (map? (:env execution))))
      (tools/invalid! "env must be a map of strings" {:argument :env}))
    (when (contains? options :method) (tools/operand! method :method))
    (when (contains? options :paginate)
      (when-not (boolean? paginate) (tools/invalid! "paginate must be boolean" {})))
    (doseq [key [:fields :raw-fields] :when (contains? options key)]
      (when-not (and (vector? (get options key)) (every? string? (get options key)))
        (tools/invalid! "API fields must be vectors of key=value strings" {:argument key})))
    (let [args (vec (concat ["api" endpoint] (when method ["--method" method])
                            (mapcat #(vector "-F" %) fields)
                            (mapcat #(vector "-f" %) raw-fields)
                            (when paginate ["--paginate" "--slurp"])))
          execution (cond-> execution repo (update :env #(assoc (or % {}) "GH_REPO" repo)))
          {:keys [out err exit]} (run args execution)
          value (parse out)]
      (if paginate
        (do (when-not (vector? value)
              (throw (ex-info "Expected a slurped JSON page array after gh completed"
                              {:kind :invalid-command-output :operation :api-pagination
                               :command "gh" :argv args :cwd (tools/directory! (:cwd execution))
                               :exit exit :stdout out :stderr err})))
            (combine-pages value))
        value))))

(def pr-list-fields
  ["number" "title" "state" "isDraft" "author" "headRefName" "baseRefName" "url" "updatedAt"])
(def pr-view-fields
  (into pr-list-fields ["body" "labels" "reviewDecision" "mergeable" "mergeStateStatus"
                        "additions" "deletions" "changedFiles" "createdAt"]))
(def issue-list-fields
  ["number" "title" "state" "author" "labels" "assignees" "url" "updatedAt"])
(def issue-view-fields (into issue-list-fields ["body" "createdAt" "closedAt"]))
(def check-fields ["name" "state" "bucket" "workflow" "link" "startedAt" "completedAt"])

(defn field-names
  "Normalize comma-separated text or a vector of string/keyword gh field names."
  [fields]
  (when-not (or (nil? fields) (string? fields)
                 (and (vector? fields) (every? #(or (string? %) (keyword? %)) fields)))
    (tools/invalid! "fields must be text or a vector of field names" {}))
  (->> (if (string? fields) (str/split fields #",") fields)
       (map #(str/trim (name %))) (remove str/blank?) vec))

(defn- json-args [fields defaults]
  ["--json" (str/join "," (or (seq (field-names fields)) defaults))])
(defn- repo-args [repo] (when repo ["--repo" repo]))

(defn- list-args [{:keys [head state limit labels] :as options}]
  (when (contains? options :head) (tools/operand! head :head))
  (when (contains? options :state) (tools/operand! state :state))
  (when (contains? options :limit) (tools/integer! limit 1 10000 :limit))
  (when (contains? options :labels)
    (when-not (and (vector? labels) (every? string? labels))
      (tools/invalid! "labels must be a vector of strings" {})))
  (concat (when head ["--head" head]) (when state ["--state" state]) (when limit ["--limit" (str limit)])
          (mapcat #(vector "--label" %) labels)))

(defn- list-items [kind defaults allowed {:keys [repo fields] :as options}]
  (let [execution (options! options (into #{:repo :fields :state :limit :labels} allowed))
        args (vec (concat [kind "list"] (repo-args repo) (list-args options)
                          (json-args fields defaults)))]
    (parse (:out (run args execution)))))

(defn- view-item [kind defaults item {:keys [repo fields] :as options}]
  (let [execution (options! options #{:repo :fields})]
    (when (some? item)
      (if (integer? item) (tools/integer! item 1 Long/MAX_VALUE :item)
          (tools/operand! item :item)))
    (parse (:out (run (vec (concat [kind "view"] (when (some? item) [(str item)])
                                   (repo-args repo) (json-args fields defaults))) execution)))))

(defn pr-list
  "List PRs. Required :cwd; optional :repo/:fields/:state/:limit/:labels, and
  :head for the PRs whose head is that branch."
  [options] (list-items "pr" pr-list-fields #{:head} options))
(defn pr-view "Read a PR by number, URL or branch; nil selects cwd's branch. Required :cwd."
  [pr options] (view-item "pr" pr-view-fields pr options))
(defn issue-list "List issues. Required :cwd; optional :repo/:fields/:state/:limit/:labels."
  [options] (list-items "issue" issue-list-fields #{} options))
(defn issue-view "Read an explicit issue number or URL. Required :cwd."
  [issue options]
  (when (nil? issue) (tools/invalid! "Issue identity is required" {}))
  (view-item "issue" issue-view-fields issue options))

(defn summarize-checks
  "Summarize gh check objects with string keys. Failure outranks pending;
  unrecognized buckets produce :unknown rather than an assumed pass.
  Skipping-only is :pass in the sense of no failed/pending checks; :counts
  retains zero actual passes."
  [checks]
  (when-not (and (vector? checks) (every? map? checks))
    (throw (ex-info "Expected a JSON array of check objects" {:kind :invalid-command-output})))
  (let [bucket #(get {"pass" :pass "fail" :fail "pending" :pending
                     "skipping" :skipping "cancel" :cancel} (get % "bucket") :unknown)
        counts (merge {:pass 0 :fail 0 :pending 0 :skipping 0 :cancel 0}
                      (frequencies (map bucket checks)))]
    {:counts counts
     :state (cond (pos? (+ (:fail counts) (:cancel counts))) :fail
                  (pos? (:pending counts)) :pending
                  (pos? (get counts :unknown 0)) :unknown
                  (seq checks) :pass :else :none)}))

(defn pr-checks
  "Read PR checks and their summary. Accept exits 0/1/8 defensively and derive
  state from JSON buckets, including exit 0 with pending/failed checks. Retain
  :exit/:stderr; authentication/API failures still throw command-failed.
  :state :none means gh reported no checks; it is not a pass. Required :cwd."
  [pr {:keys [repo] :as options}]
  (let [execution (options! options #{:repo})]
    (when (some? pr)
      (if (integer? pr) (tools/integer! pr 1 Long/MAX_VALUE :pr) (tools/operand! pr :pr)))
    (let [args (vec (concat ["pr" "checks"] (when (some? pr) [(str pr)])
                            (repo-args repo) (json-args nil check-fields)))
          {:keys [exit out err]} (run args (assoc execution :ok-exits #{0 1 8}))
          parsed (try-parse out)
          checks (cond
                   (and (not (zero? exit)) (str/blank? out)
                        (str/includes? err "no checks reported")) []
                   (and parsed (vector? (:value parsed))) (:value parsed)
                   :else (throw (ex-info (str "gh pr checks: " (str/trim err))
                                         (cond-> {:kind :command-failed :command "gh" :argv args
                                                  :cwd (tools/directory! (:cwd execution))
                                                  :exit exit :stdout out :stderr err}
                                           parsed (assoc :body (:value parsed))))))]
      (assoc (summarize-checks checks) :checks checks :exit exit :stderr err))))
