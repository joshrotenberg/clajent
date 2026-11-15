(ns clajent.mcp.engine-test
  (:require [clajent.core]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.engine :as e]
            [clajent.mcp.profiles :as profiles]
            [clajent.mcp.store :as store]
            [clajent.mcp.worker]))

(def fake (.getCanonicalPath (io/file "test/fixtures/fake-claude")))
(def cwd (System/getProperty "user.dir"))

(defn eng
  ([] (eng {}))
  ([profiles] (e/engine {:profiles profiles :execution-options {:binary fake}})))

(defn- spawn [eng prompt & {:as more}]
  (e/spawn eng (merge {:provider "claude" :cwd cwd :prompt prompt} more)))

(deftest spawn-wait-inspect
  (let [g (eng)
        {:keys [run state]} (spawn g "hello")]
    (is (= "running" state))
    (let [{:keys [condition-met runs]} (e/wait g [run] {})]
      (is condition-met)
      (is (= "succeeded" (:outcome (first runs))))
      (is (= "echo: hello" (get-in (first runs) [:result :text]))))
    (testing "inspect is repeatable"
      (is (= (dissoc (e/inspect g run) :progress) (dissoc (e/inspect g run) :progress))))))

(deftest failure-is-data
  (let [g (eng)
        {:keys [run]} (spawn g "please fail")
        snap (first (:runs (e/wait g [run] {})))]
    (is (= "failed" (:outcome snap)))))

(deftest wait-any-all-and-timeout
  (let [g (eng)
        fast (:run (spawn g "quick"))
        slow (:run (spawn g "sleep 3"))]
    (testing "any returns once one is done"
      (let [{:keys [condition-met runs]} (e/wait g [fast slow] {:until :any :timeout-ms 10000})]
        (is condition-met)
        (is (= #{"finished" "running"} (set (map :state runs))))))
    (testing "a wait timeout leaves the run going"
      (let [{:keys [condition-met]} (e/wait g [slow] {:timeout-ms 200})]
        (is (false? condition-met))
        (is (= "running" (:state (e/inspect g slow))))))
    (testing "all"
      (is (:condition-met (e/wait g [fast slow] {:until :all :timeout-ms 10000}))))))

(deftest follow-up-resumes-and-rejects-busy
  (let [g (eng)
        {:keys [run session]} (spawn g "sleep 1")]
    (is (thrown-with-msg? Exception #"busy" (e/follow-up g session {:prompt "again"})))
    (e/wait g [run] {})
    (let [native (get-in (e/inspect g run) [:result :native-session-id])
          next (e/follow-up g session {:prompt "again"})
          snap (first (:runs (e/wait g [(:run next)] {})))]
      (is (= session (:session next)))
      (is (= (str "echo: again (resumed " native ")") (get-in snap [:result :text])))
      (testing "a saved session resumes in a fresh engine"
        (let [saved (:saved-session snap)
              g2 (eng)
              r (e/follow-up g2 saved {:prompt "later"})]
          (is (re-find #"resumed" (get-in (first (:runs (e/wait g2 [(:run r)] {}))) [:result :text]))))))))

(deftest interrupt-settles
  (let [g (eng)
        {:keys [run]} (spawn g "sleep 30")
        snap (e/interrupt g run)]
    (is (= "cancelled" (:outcome snap)))
    (is (= "confirmed" (:settlement snap)))
    (testing "interrupting a finished run returns the same terminal snapshot"
      (is (= (:outcome snap) (:outcome (e/interrupt g run)))))))

(deftest profiles-fill-defaults
  (let [ps (profiles/parse (pr-str {:echo {:provider :claude :cwd cwd :model "haiku"}}))
        g (eng ps)
        {:keys [session run]} (e/spawn g {:profile "echo" :prompt "hi"})]
    (e/wait g [run] {})
    (is (= "haiku" (get-in (e/saved-session g session) [:config :model])))
    (is (thrown-with-msg? Exception #"unknown profile" (e/spawn g {:profile "nope" :prompt "x"})))
    (is (thrown-with-msg? Exception #"unknown keys" (profiles/parse "{:bad {:colour :red}}")))))

(deftest invalid-input-is-rejected-before-launch
  (let [g (eng)]
    (is (thrown-with-msg? Exception #"provider" (e/spawn g {:provider "gemini" :cwd cwd :prompt "x"})))
    (is (thrown-with-msg? Exception #"absolute" (e/spawn g {:provider "claude" :cwd "rel" :prompt "x"})))
    (is (thrown-with-msg? Exception #"unknown or expired" (e/inspect g "run-999")))
    (is (empty? (:runs @g)))))

(deftest close-cancels-live-work
  (let [g (eng)
        {:keys [run]} (spawn g "sleep 30")]
    (is (= {:cancelled 1 :unsettled [] :ledger []} (e/close! g)))
    (is (= "cancelled" (:outcome (e/inspect g run))))
    (is (thrown-with-msg? Exception #"closed" (spawn g "x")))))

(deftest options-reach-the-command-line
  (let [g (eng (profiles/parse (pr-str {:p {:provider :claude :cwd cwd :model "haiku" :effort "high"
                                            :native-options {:permission-mode "dontAsk" :max-turns 3}}})))
        {:keys [run]} (e/spawn g {:profile "p" :model "sonnet" :prompt "show args"})
        text (get-in (first (:runs (e/wait g [run] {}))) [:result :text])]
    (is (re-find #"--model sonnet" text) "an explicit field overrides the profile")
    (is (re-find #"--effort high" text))
    (is (re-find #"--permission-mode dontAsk" text))
    (is (re-find #"--max-turns 3" text))))

(deftest pruned-sessions-still-follow-up
  (with-redefs [e/max-retained-runs 1]
    (let [g (eng)
          {:keys [run session]} (spawn g "first")
          native (do (e/wait g [run] {}) (get-in (e/inspect g run) [:result :native-session-id]))]
      (e/wait g [(:run (spawn g "second"))] {})
      (spawn g "third")
      (is (thrown-with-msg? Exception #"unknown or expired" (e/inspect g run)) "the first run is forgotten")
      (let [next (e/follow-up g session {:prompt "again"})]
        (is (= {:native-session-id native :from-run "pruned" :skipped-runs []} (:resumed next)))
        (is (= (str "echo: again (resumed " native ")")
               (get-in (first (:runs (e/wait g [(:run next)] {}))) [:result :text])))))))

(deftest a-follow-up-reports-what-it-resumed
  (let [g (eng)
        {:keys [run session]} (spawn g "first")
        _ (e/wait g [run] {})
        early (e/follow-up g session {:prompt "die early"})
        _ (e/wait g [(:run early)] {})
        next (e/follow-up g session {:prompt "again"})]
    (is (= run (get-in next [:resumed :from-run])))
    (is (= [(:run early)] (get-in next [:resumed :skipped-runs]))
        "the newer turn that named no session is reported as skipped")))

(deftest admission-is-reserved
  (let [g (eng)
        {:keys [run session]} (spawn g "first")]
    (e/wait g [run] {})
    (swap! g assoc-in [:sessions session :reserved?] true)
    (is (thrown-with-msg? Exception #"busy" (e/follow-up g session {:prompt "x"})) "a reserved session is busy")
    (swap! g update-in [:sessions session] dissoc :reserved?)
    (testing "a failed start releases the reservation"
      (with-redefs [clajent.core/start! (fn [& _] (throw (ex-info "no start" {})))]
        (is (thrown-with-msg? Exception #"no start" (e/follow-up g session {:prompt "x"}))))
      (is (string? (:run (e/follow-up g session {:prompt "y"})))))))

(deftest a-turn-started-while-closing-is-cancelled
  (let [g (eng)
        start clajent.core/start!]
    (with-redefs [clajent.core/start! (fn [& args] (let [h (apply start args)] (e/close! g) h))]
      (let [{:keys [run]} (spawn g "sleep 30")]
        (is (= "cancelled" (:outcome (first (:runs (e/wait g [run] {:timeout-ms 15000}))))))))))

(def both {:p {:providers [:claude :codex] :timeout-ms 5000
               :claude {:model "haiku" :cwd cwd} :codex {:effort "low" :cwd cwd}}})

(deftest providers-are-balanced-by-admitted-runs
  (let [g (e/engine {:profiles both :execution-options {:binary fake}})
        claim #(#'e/claim! g :p %)]
    (testing "fewest admitted runs, so alternating counts"
      (let [picks (repeatedly 10 #(:provider (claim nil)))]
        (is (= {:claude 5 :codex 5} (frequencies picks)))
        (is (= {:claude 5 :codex 5} (:provider-counts @g)))))
    (testing "the selection says why"
      (is (= {:candidates ["claude" "codex"] :reason "fewest admitted runs"} (:selection (claim nil)))))
    (testing "an explicit provider is taken as given, without selection"
      (is (= {:provider :codex} (claim "codex"))))))

(deftest a-chooser-picks-among-the-candidates
  (let [seen (atom nil)
        g (e/engine {:profiles both :execution-options {:binary fake}
                     :choose-provider (fn [n cs counts] (reset! seen [n cs counts]) :codex)})]
    (is (= :codex (:provider (#'e/claim! g :p nil))))
    (is (= [:p [:claude :codex] {}] @seen))
    (is (= "choose-provider" (get-in (#'e/claim! g :p nil) [:selection :reason]))))
  (let [g (e/engine {:profiles both :choose-provider (fn [_ _ _] :gemini)})]
    (is (thrown-with-msg? Exception #"not one of" (#'e/claim! g :p nil))))
  (testing "nil leaves the pick to the default"
    (let [g (e/engine {:profiles both :choose-provider (fn [_ _ _] nil)})
          picks (repeatedly 6 #(#'e/claim! g :p nil))]
      (is (= {:claude 3 :codex 3} (frequencies (map :provider picks))))
      (is (= #{"fewest admitted runs"} (set (map (comp :reason :selection) picks)))))))

(deftest allowed-providers-narrow-the-candidates
  (let [g (e/engine {:profiles both :providers [:claude] :execution-options {:binary fake}})]
    (is (= :claude (:provider (#'e/claim! g :p nil))))
    (is (= ["claude"] (get-in (#'e/claim! g :p nil) [:selection :candidates])))))

(deftest a-selected-run-records-its-selection-and-counts
  (let [g (e/engine {:profiles both :execution-options {:binary fake} :choose-provider (fn [_ _ _] :claude)})]
    (testing "a spawn that fails validation gives its count back"
      (is (thrown? Exception (e/spawn g {:profile "p" :prompt "x" :cwd "relative"})))
      (is (= 0 (get-in @g [:provider-counts :claude]))))
    (let [{:keys [run session]} (e/spawn g {:profile "p" :prompt "hi"})
          snap (first (:runs (e/wait g [run] {})))]
      (is (= "claude" (:provider snap)))
      (is (= {:candidates ["claude" "codex"] :reason "choose-provider"} (:selection snap)))
      (is (= "haiku" (get-in snap [:saved-session :config :model])) "the claude section applied")
      (testing "a follow-up counts toward its session's provider, without selection"
        (let [next (e/follow-up g session {:prompt "again"})]
          (e/wait g [(:run next)] {})
          (is (nil? (:selection (e/inspect g (:run next)))))
          (is (= 2 (get-in @g [:provider-counts :claude]))))))))

(deftest several-providers-need-sections-for-their-settings
  (is (thrown-with-msg? Exception #"lists several providers, so its provider-specific fields \(:model\) belong inside a section per provider"
                        (profiles/validate-profile :p {:providers [:claude :codex] :model "sonnet"})))
  (is (= {:providers [:claude :codex] :timeout-ms 5}
         (profiles/validate-profile :p {:providers [:claude :codex] :timeout-ms 5}))
      "shared fields alone are fine"))

(deftest a-rejected-follow-up-is-not-counted
  (let [g (eng)
        {:keys [run session]} (spawn g "sleep 1")]
    (is (= 1 (get-in @g [:provider-counts :claude])))
    (is (thrown-with-msg? Exception #"busy" (e/follow-up g session {:prompt "too soon"})))
    (is (= 1 (get-in @g [:provider-counts :claude])) "the busy follow-up did not count")
    (e/wait g [run] {})
    (e/wait g [(:run (e/follow-up g session {:prompt "now"}))] {})
    (is (= 2 (get-in @g [:provider-counts :claude])))))

(defn- done [g snap] (first (:runs (e/wait g [(:run snap)] {:timeout-ms 10000}))))

(deftest a-result-reports-its-context-size
  (let [g (eng)]
    (is (= {:tokens 5000} (get-in (done g (spawn g "context 5000")) [:result :context-size])) "in the snapshot")
    (is (nil? (:context-size @(clajent.core/start! {:provider :claude :cwd cwd :prompt "hello"} {:binary fake}))))
    (is (= {:tokens 5000} (:context-size @(clajent.core/start! {:provider :claude :cwd cwd :prompt "context 5000"}
                                                          {:binary fake}))))))

(deftest affinity-follows-up-until-the-limit
  (let [g (e/engine {:execution-options {:binary fake} :affinity {:max-context-tokens 10000}})
        a (done g (spawn g "context 2000" :affinity "presa"))
        b (done g (spawn g "context 6000" :affinity "presa"))
        c (done g (spawn g "context 12000" :affinity "presa"))
        d (done g (spawn g "context 100" :affinity "presa"))]
    (testing "the first spawn starts the lane"
      (is (= {:key "presa" :action "started"} (:affinity a))))
    (testing "the next continues its conversation"
      (is (= {:key "presa" :action "followed"} (:affinity b)))
      (is (= (:session a) (:session b)))
      (is (re-find #"resumed" (get-in b [:result :text]))))
    (testing "under the limit it still follows"
      (is (= "followed" (get-in c [:affinity :action]))))
    (testing "at the limit the lane rolls to a fresh conversation"
      (is (= "rolled" (get-in d [:affinity :action])))
      (is (re-find #"12000 tokens" (get-in d [:affinity :reason])))
      (is (= (:session a) (get-in d [:affinity :previous-session])))
      (is (not= (:session a) (:session d)))
      (is (not (re-find #"resumed" (get-in d [:result :text])))))
    (testing "lanes"
      (is (= [{:affinity "presa" :session (:session d) :turns 1 :cwd cwd :context-tokens 100}]
             (e/lanes g))))
    (testing "the limit can be set per spawn"
      (is (= "rolled" (get-in (done g (spawn g "x" :affinity "presa" :affinity-max-context-tokens 50)) [:affinity :action]))))))

(deftest affinity-lanes-are-separate
  (let [g (eng)
        a (done g (spawn g "context 100" :affinity "presa"))
        b (done g (spawn g "context 100" :affinity "pod"))
        c (done g (spawn g "context 100" :affinity "presa" :model "haiku"))]
    (is (not= (:session a) (:session b)) "another affinity is another lane")
    (testing "an assignment configured differently rolls the lane"
      (is (= "rolled" (get-in c [:affinity :action])))
      (is (re-find #"configured differently" (get-in c [:affinity :reason]))))))

(deftest a-busy-lane-runs-alongside
  (let [g (eng)
        a (done g (spawn g "context 100" :affinity "presa"))
        slow (spawn g "context 100 sleep 2" :affinity "presa")
        meanwhile (spawn g "context 100" :affinity "presa")]
    (is (= "followed" (get-in slow [:affinity :action])))
    (is (= "parallel" (get-in meanwhile [:affinity :action])))
    (is (not= (:session a) (:session meanwhile)))
    (done g slow)
    (done g meanwhile)
    (testing "the lane stays on its own conversation"
      (is (= (:session a) (:session (spawn g "context 100" :affinity "presa")))))))

(deftest unknown-context-rolls-the-lane
  (let [g (eng)
        a (done g (spawn g "hello" :affinity "presa"))
        b (spawn g "again" :affinity "presa")]
    (is (= "started" (get-in a [:affinity :action])))
    (is (= "rolled" (get-in b [:affinity :action])))
    (is (re-find #"no context size" (get-in b [:affinity :reason])))))

(deftest a-run-limit-rolls-the-lane
  (let [g (e/engine {:execution-options {:binary fake} :affinity {:max-runs 2}})
        runs (mapv (fn [_] (done g (spawn g "context 100" :affinity "presa"))) (range 3))]
    (is (= ["started" "followed" "rolled"] (mapv #(get-in % [:affinity :action]) runs)))))

(deftest affinity-input-is-checked
  (let [g (eng)]
    (is (thrown-with-msg? Exception #"nonblank" (spawn g "x" :affinity " ")))
    (is (thrown-with-msg? Exception #"positive integer" (spawn g "x" :affinity "p" :affinity-max-context-tokens 0)))
    (is (thrown-with-msg? Exception #"ephemeral" (spawn g "x" :affinity "p" :ephemeral true)))))

;; Provider health

(defn- health-of [g provider]
  (some-> (first (filter #(= provider (:provider %)) (:providers (e/status g))))
          (dissoc :running :queued)))

(deftest a-usage-limit-marks-the-provider-until-it-resets
  (let [g (eng)
        before (done g (spawn g "hello"))
        failed (done g (spawn g "usage limit 4102444800"))]
    (is (= :usage-limit (get-in failed [:result :error :kind])))
    (testing "status names the mark"
      (is (= {:provider "claude" :state "usage-limit" :until "2100-01-01T00:00:00Z" :run (:run failed)
              :reason "claude is at its usage limit until 2100-01-01T00:00:00Z" :limit-type "five_hour"}
             (dissoc (health-of g "claude") :since)))
      (is (= {:provider "codex" :state "ok"} (health-of g "codex"))))
    (testing "an explicit spawn on it fails at once"
      (is (thrown-with-msg? Exception #"claude is at its usage limit until 2100-01-01T00:00:00Z"
                            (spawn g "again"))))
    (testing "so does a follow-up"
      (is (thrown-with-msg? Exception #"usage limit" (e/follow-up g (:session before) {:prompt "again"}))))))

(deftest a-usage-limit-without-a-reset-time-uses-the-default
  (let [g (e/engine {:execution-options {:binary fake} :health {:usage-limit-ms 60000}})
        t0 (java.time.Instant/now)
        _ (done g (spawn g "usage limit 0"))
        until (java.time.Instant/parse (:until (health-of g "claude")))]
    (is (not (.isBefore until (.plusSeconds t0 59))))
    (is (.isBefore until (.plusSeconds t0 90)))))

(deftest a-capacity-error-marks-without-blocking
  (let [g (e/engine {:execution-options {:binary fake} :health {:capacity-ms 600000}})
        slow (spawn g "sleep 2")
        _ (done g (spawn g "overloaded"))]
    (is (= "capacity" (:state (health-of g "claude"))))
    (testing "a run that started before the mark does not clear it"
      (done g slow)
      (is (= "capacity" (:state (health-of g "claude")))))
    (testing "an explicit spawn still runs, and its success clears the mark"
      (is (= "succeeded" (:outcome (done g (spawn g "hello")))))
      (is (= "ok" (:state (health-of g "claude")))))))

(deftest a-mark-expires
  (let [g (e/engine {:execution-options {:binary fake} :health {:capacity-ms 1}})]
    (done g (spawn g "overloaded"))
    (Thread/sleep 20)
    (is (= "ok" (:state (health-of g "claude"))))))

(defn- mark [kind] {:kind kind :until "2100-01-01T00:00:00Z" :since "2026-01-01T00:00:00Z" :run "run-0"})

(deftest selection-picks-around-marked-providers
  (let [g (e/engine {:profiles both :execution-options {:binary fake}})
        claim #(#'e/claim! g :p nil)
        marks! #(swap! g assoc :health-marks %)]
    (testing "a provider at its usage limit is skipped"
      (marks! {:claude (mark :usage-limit)})
      (let [{:keys [provider selection]} (claim)]
        (is (= :codex provider))
        (is (= {"claude" "claude is at its usage limit until 2100-01-01T00:00:00Z"} (:skipped selection)))
        (is (= ["claude" "codex"] (:candidates selection)))))
    (testing "a capacity-marked provider is avoided"
      (marks! {:claude (mark :capacity)})
      (is (every? #(= :codex %) (repeatedly 4 #(:provider (claim))))))
    (testing "but used when the rest are at their usage limit"
      (marks! {:claude (mark :capacity) :codex (mark :usage-limit)})
      (is (= :claude (:provider (claim)))))
    (testing "all at their usage limit is an error"
      (marks! {:claude (mark :usage-limit) :codex (mark :usage-limit)})
      (is (thrown-with-msg? Exception #"usage limit" (claim))))
    (testing "an explicit provider at its usage limit is an error"
      (marks! {:codex (mark :usage-limit)})
      (is (thrown-with-msg? Exception #"codex is at its usage limit" (#'e/claim! g :p "codex"))))
    (testing "expired marks are ignored"
      (marks! {:claude (assoc (mark :usage-limit) :until "2020-01-01T00:00:00Z")})
      (is (nil? (:skipped (:selection (claim))))))))

(deftest a-lane-on-a-limited-provider-rolls
  (let [g (eng)
        a (done g (spawn g "context 100" :affinity "lim"))
        lane (get-in @g [:lanes ["lim" nil cwd]])]
    (is (= [:follow] (#'e/lane-decision g lane {:provider "claude" :cwd cwd :prompt "x"} 120000)))
    (swap! g assoc :health-marks {:claude (mark :usage-limit)})
    (is (= [:fresh "rolled" "claude is at its usage limit until 2100-01-01T00:00:00Z"]
           (#'e/lane-decision g lane {:provider "claude" :cwd cwd :prompt "x"} 120000)))
    (is (= (:session a) (:session lane)))))

(deftest a-run-records-its-recipe
  (let [g (eng)
        r {:name "review" :target "pr"}
        running (spawn g "sleep 1" :recipe r)
        finished (done g running)]
    (testing "on the snapshot, running and finished"
      (is (= r (:recipe running)))
      (is (= r (:recipe finished)))
      (is (= r (:recipe (e/inspect g (:run running))))))
    (testing "not on the session's configuration"
      (is (not (contains? (:config (:saved-session finished)) :recipe)))
      (is (not (contains? (get-in @g [:sessions (:session finished) :config]) :recipe))))
    (testing "a follow-up records its own recipe, or none"
      (let [again (done g (e/follow-up g (:session finished) {:prompt "x" :recipe {:name "explain"}}))
            raw (done g (e/follow-up g (:session finished) {:prompt "y"}))]
        (is (= {:name "explain"} (:recipe again)))
        (is (not (contains? raw :recipe)))
        (is (= r (:recipe (e/inspect g (:run running)))) "earlier runs keep theirs")))
    (testing "a spawn without one records none"
      (is (not (contains? (done g (spawn g "z")) :recipe))))
    (testing "invalid values are refused before anything starts"
      (doseq [bad ["review" {} {:name ""} {:name "r" :target ""} {:name "r" :target :pr} {:name "r" :extra 1}]]
        (is (thrown-with-msg? Exception #"recipe must be" (spawn g "x" :recipe bad)) (pr-str bad)))
      (is (thrown-with-msg? Exception #"recipe must be"
                            (e/follow-up g (:session finished) {:prompt "x" :recipe {:name 1}}))))))

(deftest a-lane-follows-when-only-the-recipe-differs
  (let [g (eng)
        a (done g (spawn g "context 100" :affinity "lane" :recipe {:name "explain"}))
        b (done g (spawn g "context 100" :affinity "lane" :recipe {:name "design"}))]
    (is (= "followed" (get-in b [:affinity :action])))
    (is (= (:session a) (:session b)))
    (is (= [{:name "explain"} {:name "design"}] [(:recipe a) (:recipe b)]))))

(defn- temp-dir []
  (.getCanonicalPath (.toFile (java.nio.file.Files/createTempDirectory "dc" (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn- sh [dir & args]
  (let [p (.start (doto (ProcessBuilder. ^java.util.List (vec args)) (.directory (io/file dir)) (.redirectErrorStream true)))
        out (slurp (.getInputStream p))]
    (when-not (zero? (.waitFor p)) (throw (ex-info (str args " failed: " out) {})))
    out))

(defn- repo
  "A new repository with one commit, as a canonical path."
  []
  (let [dir (io/file (temp-dir) "proj")]
    (.mkdirs dir)
    (sh dir "git" "init" "-q" "-b" "main")
    (sh dir "git" "config" "user.name" "Test")
    (sh dir "git" "config" "user.email" "test@example.com")
    (spit (io/file dir "README") "hi\n")
    (sh dir "git" "add" "-A")
    (sh dir "git" "commit" "-qm" "first")
    (.getCanonicalPath dir)))

(deftest default-cwd-is-checked-against-the-roots
  (let [root (temp-dir)
        outside (temp-dir)]
    (is (thrown-with-msg? Exception #"default-cwd.*outside the allowed roots"
                          (e/engine {:roots [root] :default-cwd outside})))
    (is (some? (e/engine {:roots [root] :default-cwd root :execution-options {:binary fake}})))))

(deftest default-cwd-applies-only-without-a-cwd
  (let [default (temp-dir)
        g (e/engine {:default-cwd default
                     :profiles {:here {:provider :claude :cwd cwd}}
                     :execution-options {:binary fake}})
        cwd-of #(get-in (first (:runs (e/wait g [(:run %)] {}))) [:saved-session :cwd])]
    (testing "a profile's cwd is kept"
      (is (= cwd (cwd-of (e/spawn g {:profile "here" :prompt "hi"})))))
    (testing "a blank cwd is a missing one"
      (is (= default (cwd-of (e/spawn g {:provider "claude" :cwd "  " :prompt "hi"})))))))

(deftest default-cwd-is-the-repository-of-a-worktree
  (let [dir (repo)
        g (e/engine {:default-cwd dir :execution-options {:binary fake}})
        snap (first (:runs (e/wait g [(:run (e/spawn g {:provider "claude" :prompt "write x.txt" :worktree true}))]
                                   {:timeout-ms 15000})))]
    (is (= "succeeded" (:outcome snap)))
    (is (= (str dir ".worktrees/") (subs (get-in snap [:worktree :path]) 0 (inc (count (str dir ".worktrees"))))))))


(deftest rejected-saved-follow-up-leaves-no-session
  (doseq [[config opts closed? blocked?]
          [[{:ephemeral true} {:prompt "again"} false false]
           [{} {:prompt "again" :timeout-ms -1} false false]
           [{} {:prompt "again"} true false]
           [{} {:prompt "again"} false true]]]
    (let [s (store/memory)
          g (e/engine {:store s :execution-options {:binary fake}})
          saved {:provider "claude" :native-session-id "saved" :cwd cwd :config config}]
      (when closed? (e/close! g))
      (when blocked?
        (store/mark-provider! s :claude {:kind :usage-limit :since "2026-01-01T00:00:00Z"
                                       :until "2100-01-01T00:00:00Z"}))
      (is (thrown? Exception (e/follow-up g saved opts)))
      (is (nil? (store/session s "session-1")))
      (is (empty? (:sessions @g))))))

(deftest alive-fails-safe
  (let [pid (.pid (java.lang.ProcessHandle/current))
        started (#'e/start-instant (java.lang.ProcessHandle/current))
        alive? #'e/alive?]
    (testing "a pid that does not exist is gone"
      (is (false? (alive? {:pid 999999999 :started "1970-01-01T00:00:00Z"}))))
    (testing "a live process with the owner's start instant is alive"
      (is (true? (alive? {:pid pid :started started})))
      (is (true? (alive? {:pid pid}))))
    (testing "a live process that started at another instant is a reused pid, so gone"
      (is (false? (alive? {:pid pid :started "1970-01-01T00:00:00Z"}))))
    (testing "a live process whose start instant cannot be read is treated as alive"
      (with-redefs-fn {#'e/start-instant (constantly nil)}
        #(is (true? (alive? {:pid pid :started "1970-01-01T00:00:00Z"})))))))

(deftest a-failing-mark-lost-does-not-fail-the-engine
  (let [s #_{:clj-kondo/ignore [:missing-protocol-method]}
          (reify store/Store
            (mark-lost! [_ _ _] (throw (ex-info "store down" {}))))
        err (java.io.StringWriter.)
        g (binding [*err* err] (e/engine {:store s :execution-options {:binary fake}}))]
    (is (some? g))
    (is (re-find #"store down" (str err)))))

(defn- idle-timed-out! [g run]
  (try
    (is (nat-int? (get-in (e/inspect g run) [:progress :last-event-ms])))
    (let [snap (first (:runs (e/wait g [run] {:timeout-ms 5000})))]
      (is (= "timed_out" (:outcome snap)))
      (is (= :idle-timeout (get-in snap [:result :error :kind]))))
    (finally (e/interrupt g run))))

(deftest assignment-idle-timeout-through-the-engine
  (let [g (eng)
        {:keys [run]} (spawn g "sleep 30" :timeout-ms 10000 :idle-timeout-ms 500)]
    (idle-timed-out! g run)))

(deftest profile-idle-timeout-through-the-engine
  (let [g (eng {:idle {:provider :claude :idle-timeout-ms 500}})
        {:keys [run]} (spawn g "sleep 30" :timeout-ms 10000 :profile "idle")]
    (idle-timed-out! g run)))

;; Run limits

(defn- limited [limits] (e/engine {:max-running limits :execution-options {:binary fake}}))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo ex ex)))

(deftest a-spawn-over-the-total-limit-is-refused-with-the-holders
  (let [g (limited {:total 2})
        a (spawn g "sleep 5")
        b (spawn g "sleep 5")
        ex (refusal #(spawn g "hi"))]
    (try
      (is (:clajent.mcp/invalid (ex-data ex)))
      (is (re-find #"run limit reached: 2 running of 2" (ex-message ex)))
      (is (= (sort [(:run a) (:run b)]) (:runs (ex-data ex))))
      (is (every? #(re-find (re-pattern %) (ex-message ex)) [(:run a) (:run b)]))
      (testing "a place frees when a run is interrupted"
        (e/interrupt g (:run a))
        (is (= "running" (:state (spawn g "sleep 5")))))
      (finally (e/close! g)))))

(deftest a-spawn-over-a-provider-limit-is-refused
  (let [g (limited {:per-provider {:claude 1}})
        a (spawn g "sleep 5")
        ex (refusal #(spawn g "hi"))]
    (try
      (is (re-find #"claude run limit reached: 1 running of 1" (ex-message ex)))
      (is (= [(:run a)] (:runs (ex-data ex))))
      (testing "another provider is not limited"
        (is (= "running" (:state (spawn g "sleep 5" :provider "codex")))))
      (finally (e/close! g)))))

(deftest a-follow-up-counts-against-the-limit
  (let [g (limited {:total 1})
        {:keys [run session]} (spawn g "hi")]
    (try
      (e/wait g [run] {:timeout-ms 10000})
      (let [f (e/follow-up g session {:prompt "sleep 5"})]
        (is (= "running" (:state f)))
        (is (thrown-with-msg? Exception #"busy" (e/follow-up g session {:prompt "again"})))
        (is (re-find #"run limit reached" (ex-message (refusal #(spawn g "x"))))))
      (finally (e/close! g)))))

(deftest a-provider-choice-prefers-a-free-place
  (let [g (e/engine {:max-running {:per-provider {:claude 1 :codex 1}}
                     :profiles {:any {:providers [:claude :codex] :cwd cwd}}
                     :execution-options {:binary fake}})]
    (try
      (let [a (e/spawn g {:profile "any" :prompt "sleep 5"})
            b (e/spawn g {:profile "any" :prompt "sleep 5"})]
        (is (= #{"claude" "codex"} (set [(:provider a) (:provider b)])))
        (is (re-find #"run limit reached" (ex-message (refusal #(e/spawn g {:profile "any" :prompt "x"}))))))
      (finally (e/close! g)))))

(deftest a-queued-spawn-starts-when-a-run-finishes
  (let [g (limited {:total 1})
        a (spawn g "sleep 1")
        q (spawn g "queued hello" :queue true)]
    (try
      (is (= "queued" (:state q)))
      (is (string? (:run q)))
      (is (= "queued" (:state (e/inspect g (:run q)))))
      (is (= {:running 1 :queued 1} (select-keys (first (:providers (e/status g))) [:running :queued])))
      (let [{:keys [condition-met runs]} (e/wait g [(:run q)] {:timeout-ms 15000})
            snap (first runs)]
        (is condition-met)
        (is (= (:run q) (:run snap)))
        (is (= "echo: queued hello" (get-in snap [:result :text]))))
      (is (= "succeeded" (:outcome (e/inspect g (:run a)))))
      (is (= 0 (:queued (first (:providers (e/status g))))))
      (finally (e/close! g)))))

(deftest a-queued-run-can-be-interrupted
  (let [g (limited {:total 1})
        a (spawn g "sleep 5")
        q (spawn g "never" :queue true)]
    (try
      (is (= "queued" (:state q)))
      (let [snap (e/interrupt g (:run q))]
        (is (= "finished" (:state snap)))
        (is (= "cancelled" (:outcome snap))))
      (is (= "cancelled" (:outcome (e/inspect g (:run q)))))
      (is (:condition-met (e/wait g [(:run q)] {:timeout-ms 1000})))
      (testing "it never starts"
        (e/interrupt g (:run a))
        (Thread/sleep 500)
        (is (= "cancelled" (:outcome (e/inspect g (:run q))))))
      (is (= 0 (:queued (first (:providers (e/status g))))))
      (finally (e/close! g)))))

(deftest queue-is-a-boolean-and-not-with-affinity
  (let [g (limited {:total 1})]
    (is (thrown-with-msg? Exception #"queue must be a boolean" (spawn g "x" :queue "yes")))
    (is (thrown-with-msg? Exception #"affinity cannot be queued" (spawn g "x" :queue true :affinity "a")))
    (is (thrown-with-msg? Exception #"max-running" (e/engine {:max-running {:total 0}})))))

;; Review follow-ups to the run limits

(defn- await-true [f] (loop [n 100] (cond (f) true (zero? n) false :else (do (Thread/sleep 100) (recur (dec n))))))

(defn- wrapping
  "Store s with some operations replaced: overrides maps an operation's
  keyword to a function of its arguments (not the store). Protocol methods
  cannot be redefined with with-redefs on the JVM, so tests wrap the store."
  [s overrides]
  (let [op (fn [k real] (get overrides k real))]
    (reify store/Store
      (next-id! [_ kind] ((op :next-id! #(store/next-id! s %)) kind))
      (put-session! [_ x] ((op :put-session! #(store/put-session! s %)) x))
      (delete-session! [_ sid] ((op :delete-session! #(store/delete-session! s %)) sid))
      (session [_ sid] ((op :session #(store/session s %)) sid))
      (claim-session! [_ sid owner stale?] ((op :claim-session! #(store/claim-session! s %1 %2 %3)) sid owner stale?))
      (release-session! [_ sid owner] ((op :release-session! #(store/release-session! s %1 %2)) sid owner))
      (put-starting! [_ r t] ((op :put-starting! #(store/put-starting! s %1 %2)) r t))
      (claim-launch! [_ rid token owner] ((op :claim-launch! #(store/claim-launch! s %1 %2 %3)) rid token owner))
      (expire-launch! [_ rid snap] ((op :expire-launch! #(store/expire-launch! s %1 %2)) rid snap))
      (fail-launch! [_ rid owner snap] ((op :fail-launch! #(store/fail-launch! s %1 %2 %3)) rid owner snap))
      (reopen-spec [_] ((op :reopen-spec #(store/reopen-spec s))))
      (put-run! [_ r] ((op :put-run! #(store/put-run! s %)) r))
      (live-runs [_ alive?] ((op :live-runs #(store/live-runs s %)) alive?))
      (claim-slot! [_ id provider owner limits alive?]
        ((op :claim-slot! #(store/claim-slot! s %1 %2 %3 %4 %5)) id provider owner limits alive?))
      (release-slot! [_ id] ((op :release-slot! #(store/release-slot! s %)) id))
      (finish-run! [_ rid finish] ((op :finish-run! #(store/finish-run! s %1 %2)) rid finish))
      (lose-run! [_ rid owner snapshot] ((op :lose-run! #(store/lose-run! s %1 %2 %3)) rid owner snapshot))
      (mark-lost! [_ alive? f] ((op :mark-lost! #(store/mark-lost! s %1 %2)) alive? f))
      (request-cancel! [_ rid by] ((op :request-cancel! #(store/request-cancel! s %1 %2)) rid by))
      (run [_ rid] ((op :run #(store/run s %)) rid))
      (runs [_ opts] ((op :runs #(store/runs s %)) opts))
      (lane [_ k] ((op :lane #(store/lane s %)) k))
      (put-lane! [_ k l] ((op :put-lane! #(store/put-lane! s %1 %2)) k l))
      (bump-lane! [_ k sid] ((op :bump-lane! #(store/bump-lane! s %1 %2)) k sid))
      (lanes [_] ((op :lanes #(store/lanes s))))
      (mark-provider! [_ p m] ((op :mark-provider! #(store/mark-provider! s %1 %2)) p m))
      (clear-provider! [_ p since] ((op :clear-provider! #(store/clear-provider! s %1 %2)) p since))
      (provider-marks [_] ((op :provider-marks #(store/provider-marks s))))
      (forget-runs! [_ before] ((op :forget-runs! #(store/forget-runs! s %)) before))
      (close! [_] ((op :close! #(store/close! s)))))))

(defn- down [& _] (throw (ex-info "store down" {})))

(deftest a-slot-is-kept-while-an-unregistered-run-may-still-run
  (let [s (store/memory)
        g (e/engine {:store (wrapping s {:put-run! down}) :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (let [ex (with-redefs [e/interrupt-settle-ms 200
                             clajent.core/cancel! (fn [_] nil)]
                 (refusal #(spawn g "sleep 2")))]
        (is (:clajent.mcp.engine/still-running (ex-data ex)))
        (testing "its place is held while it runs"
          (is (= 1 (count (store/live-runs s (constantly true)))))
          (is (re-find #"run limit reached" (ex-message (refusal #(spawn g "x"))))))
        (testing "and freed when it ends"
          (is (await-true #(empty? (store/live-runs s (constantly true)))))
          (is (empty? (:slots @g)))))
      (finally (e/close! g)))))

(deftest a-slot-is-kept-when-registration-and-releasing-the-session-both-fail
  (let [s (store/memory)
        g (e/engine {:store (wrapping s {:put-run! down :release-session! down})
                     :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (let [ex (with-redefs [e/interrupt-settle-ms 200
                             clajent.core/cancel! (fn [_] nil)]
                 (refusal #(spawn g "sleep 2")))]
        (is (:clajent.mcp.engine/still-running (ex-data ex)) "the error says the run may still be running")
        (is (= "store down" (ex-message ex)))
        (testing "its place is held while it runs"
          (is (= 1 (count (store/live-runs s (constantly true)))))
          (is (re-find #"run limit reached" (ex-message (refusal #(spawn g "x"))))))
        (testing "and freed when it ends, though releasing the session failed"
          (is (await-true #(empty? (store/live-runs s (constantly true)))))))
      (finally (e/close! g)))))

(defn- lingering-process []
  (.start (ProcessBuilder. ["sleep" "30"])))

(defn- stub-turns
  "A start! replacement: each call returns a handle already holding the next
  of results."
  [results]
  (let [n (atom -1)]
    (fn [& _] (doto (promise) (deliver (nth results (swap! n inc)))))))

(defn- stopped-but-alive [^Process p]
  {:status :completed :text "ok"
   :native {:process {:pid (.pid p) :alive? true :phase :stop-failed}}})

(deftest capacity-is-held-until-the-process-has-exited
  (let [p (lingering-process)
        g (e/engine {:store (store/memory) :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (with-redefs [clajent.core/start! (stub-turns [(stopped-but-alive p) {:status :completed :text "two"}])
                    clajent.core/snapshot (constantly {})
                    clajent.core/cancel! (constantly true)]
        (let [{:keys [run]} (spawn g "one")]
          (Thread/sleep 300)
          (testing "a terminal result whose process is alive leaves the run running, holding its place"
            (is (= "running" (:state (e/inspect g run))))
            (is (re-find #"run limit reached" (ex-message (refusal #(spawn g "two"))))))
          (.destroyForcibly p)
          (testing "when the process exits the run finishes and the place frees"
            (is (:condition-met (e/wait g [run] {:timeout-ms 10000})))
            ;; the stubbed second turn is already complete, so under load the
            ;; run can be finished by the time spawn returns; not being refused
            ;; is what shows the place freed
            (is (contains? #{"running" "finished"} (:state (spawn g "two")))))
          (e/close! g)))
      (finally (.destroyForcibly p)))))

(deftest a-failed-registration-keeps-the-slot-until-a-stopping-process-exits
  (let [p (lingering-process)
        s (store/memory)
        g (e/engine {:store (wrapping s {:put-run! down}) :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (with-redefs [clajent.core/start! (stub-turns [(stopped-but-alive p)])
                    clajent.core/cancel! (constantly true)]
        (let [ex (refusal #(spawn g "one"))]
          (is (:clajent.mcp.engine/still-running (ex-data ex)))
          (is (= 1 (count (store/live-runs s (constantly true)))))
          (.destroyForcibly p)
          (is (await-true #(empty? (store/live-runs s (constantly true)))))))
      (finally (.destroyForcibly p) (e/close! g)))))

(deftest a-finish-run-that-works-on-a-retry-is-recorded
  (let [s (store/memory)
        n (atom 0)
        g (e/engine {:store (wrapping s {:finish-run! (fn [& args]
                                                        (if (< (swap! n inc) 2) (throw (ex-info "blip" {})) (apply store/finish-run! s args)))})
                     :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (with-redefs [e/finish-backoff-ms 1]
        (let [{:keys [run]} (spawn g "again")]
          (e/wait g [run] {:timeout-ms 10000})
          (is (= "finished" (:state (store/run s run))))
          (is (= 2 @n))
          (is (= "running" (:state (spawn g "sleep 1"))))))
      (finally (e/close! g)))))

(deftest a-store-that-is-down-for-a-while-frees-the-slot-on-the-next-claim
  (let [s (store/memory)
        down? (atom true)
        attempts (atom 0)
        a (e/engine {:store (wrapping s {:finish-run! (fn [& args]
                                                        (swap! attempts inc)
                                                        (when @down? (throw (ex-info "store down" {})))
                                                        (apply store/finish-run! s args))})
                     :max-running {:total 1} :execution-options {:binary fake}})
        b (e/engine {:store s :max-running {:total 1} :execution-options {:binary fake}})
        err (java.io.StringWriter.)]
    (try
      (with-redefs [e/finish-backoff-ms 1
                    e/sweep-ms 200]
        (binding [*err* err]
          (let [{:keys [run]} (spawn a "hi")
                snap (first (:runs (e/wait a [run] {:timeout-ms 10000})))]
            (is (= "succeeded" (:outcome snap)))
            (is (<= e/finish-retries @attempts))
            (is (re-find #"could not be recorded: store down" (str err)))
            (testing "its running row still counts in another engine"
              (is (= "running" (:state (store/run s run))))
              (is (re-find #"run limit reached" (ex-message (refusal #(spawn b "x"))))))
            (testing "and in its own engine while the store is down"
              (is (re-find #"run limit reached" (ex-message (refusal #(spawn a "x"))))))
            (testing "once the store works, the next claim frees the slot"
              (reset! down? false)
              (is (= "running" (:state (spawn a "sleep 1"))))
              (is (= "finished" (:state (store/run s run)))))))
        (is (await-true #(empty? (:unsettled @a)))))
      (finally (reset! down? false) (e/close! a) (e/close! b)))))

(deftest the-sweep-records-an-unrecorded-run-without-a-claim
  (let [s (store/memory)
        down? (atom true)
        a (e/engine {:store (wrapping s {:finish-run! (fn [& args]
                                                        (when @down? (throw (ex-info "store down" {})))
                                                        (apply store/finish-run! s args))})
                     :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (with-redefs [e/finish-backoff-ms 1
                    e/sweep-ms 100]
        (binding [*err* (java.io.StringWriter.)]
          (let [{:keys [run]} (spawn a "hi")]
            (e/wait a [run] {:timeout-ms 10000})
            (is (= "running" (:state (store/run s run))))
            (reset! down? false)
            (is (await-true #(= "finished" (:state (store/run s run)))))
            (is (await-true #(empty? (:unsettled @a)))))))
      (finally (reset! down? false) (e/close! a)))))

(deftest a-session-read-that-throws-during-completion-still-records-the-run
  (let [s (store/memory)
        thrown (atom false)
        g (e/engine {:store (wrapping s {:session (fn [sid]
                                                    (when (compare-and-set! thrown false true) (throw (ex-info "store down" {})))
                                                    (store/session s sid))})
                     :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (binding [*err* (java.io.StringWriter.)]
        (let [{:keys [run]} (spawn g "hi")]
          (e/wait g [run] {:timeout-ms 10000})
          (is @thrown)
          (testing "the row is finished with a minimal lost snapshot"
            (is (= "finished" (:state (store/run s run))))
            (is (= "lost" (:outcome (:snapshot (store/run s run))))))
          (testing "and a later spawn is admitted"
            (is (= "running" (:state (spawn g "sleep 1")))))))
      (finally (e/close! g)))))

(deftest a-release-that-fails-once-after-validation-fails-is-retried-on-the-next-claim
  (let [s (store/memory)
        fail? (atom true)
        g (e/engine {:store (wrapping s {:release-slot! (fn [id]
                                                          (when (compare-and-set! fail? true false) (throw (ex-info "store down" {})))
                                                          (store/release-slot! s id))})
                     :max-running {:total 1} :execution-options {:binary fake}})]
    (try
      (with-redefs [e/sweep-ms 60000]
        (binding [*err* (java.io.StringWriter.)]
          (let [ex (refusal #(spawn g "x" :cwd "/no/such/dir"))]
            (is (re-find #"cwd" (ex-message ex)) "the caller sees the validation error"))
          (is (= 1 (count (store/live-runs s (constantly true)))) "the slot is still held")
          (is (= "running" (:state (spawn g "sleep 1"))))
          (is (empty? (:unsettled @g)))))
      (finally (e/close! g)))))

(deftest a-wait-on-a-cancelled-queued-run-returns-its-snapshot
  (let [g (limited {:total 1})
        _ (spawn g "sleep 5")
        q (spawn g "never" :queue true)
        waiter (future (e/wait g [(:run q)] {:timeout-ms 10000}))]
    (try
      (Thread/sleep 100)
      (e/interrupt g (:run q))
      (let [{:keys [condition-met runs]} @waiter]
        (is condition-met)
        (is (= "cancelled" (:outcome (first runs)))))
      (finally (e/close! g)))))

(deftest close-cancels-queued-runs-and-the-runs-they-became
  (let [g (limited {:total 1})
        a (spawn g "sleep 1")
        q (spawn g "after" :queue true)
        q2 (spawn g "behind" :queue true)]
    (is (= "queued" (:state q2)))
    (e/wait g [(:run a)] {:timeout-ms 10000})
    (let [report (e/close! g)]
      (is (every? #(= "finished" (:state (e/inspect g (:run %)))) [q q2]))
      (is (empty? (:unsettled report)))
      (testing "a queued run is cancelled, or a started one is cancelled by its own handle"
        (is (every? #(#{"cancelled" "succeeded"} (:outcome (e/inspect g (:run %)))) [q q2]))))))

(deftest queued-spawns-start-oldest-first
  (let [g (e/engine {:max-running {:total 2 :per-provider {:claude 1}}
                     :execution-options {:binary fake}})
        _ (spawn g "sleep 2")
        q1 (spawn g "first" :queue true)
        q2 (spawn g "second" :queue true)
        c (spawn g "codex" :queue true :provider "codex")]
    (try
      (is (= ["queued" "queued"] (map :state [q1 q2])))
      (testing "a younger spawn for a provider with room may start"
        (is (= "running" (:state (e/inspect g (:run c))))))
      (testing "a new queued spawn joins behind the queue"
        (let [q3 (spawn g "third" :queue true)]
          (is (= "queued" (:state q3)))
          (let [started (atom [])]
            (doseq [q [q1 q2 q3]]
              (let [snap (first (:runs (e/wait g [(:run q)] {:timeout-ms 20000})))]
                (swap! started conj (:started-at snap))))
            (is (= @started (sort @started)))
            (is (= 3 (count (remove nil? @started)))))))
      (finally (e/close! g)))))

(deftest a-new-queued-spawn-does-not-take-freed-capacity-first
  (let [g (limited {:total 1})
        a (spawn g "sleep 1")
        q1 (spawn g "older" :queue true)]
    (try
      (e/wait g [(:run a)] {:timeout-ms 10000})
      (let [q2 (spawn g "newer" :queue true)
            s1 (first (:runs (e/wait g [(:run q1)] {:timeout-ms 20000})))
            s2 (first (:runs (e/wait g [(:run q2)] {:timeout-ms 20000})))]
        (is (= "succeeded" (:outcome s1)))
        (is (= "succeeded" (:outcome s2)))
        (is (not (neg? (compare (:started-at s2) (:started-at s1)))) "the newer starts after the older"))
      (finally (e/close! g)))))

(defn- gate-dir []
  (str (.toFile (java.nio.file.Files/createTempDirectory "engine" (make-array java.nio.file.attribute.FileAttribute 0)))))

(deftest a-flexible-queued-entry-holds-back-younger-entries-for-every-provider-it-could-use
  (let [dir (gate-dir)
        gate (str dir "/gate")
        g (e/engine {:max-running {:per-provider {:claude 1 :codex 1}}
                     :profiles {:any {:providers [:claude :codex] :cwd cwd}}
                     :execution-options {:binary fake}})
        _ (spawn g (str "gate " gate))
        older (spawn g "older" :queue true)
        flexible (e/spawn g {:profile "any" :prompt "flexible" :queue true})
        younger (spawn g "younger" :queue true :provider "codex")]
    (try
      (is (= "queued" (:state older)))
      (is (= "queued" (:state flexible)))
      (testing "the younger codex entry does not start ahead of the flexible one"
        (is (= "queued" (:state younger)))
        (is (= "queued" (:state (e/inspect g (:run younger))))))
      (spit gate "go")
      (let [snaps (mapv #(first (:runs (e/wait g [(:run %)] {:timeout-ms 30000}))) [older flexible younger])
            at (mapv #(java.time.Instant/parse (:started-at %)) snaps)]
        (is (every? :started-at snaps))
        (is (not (.isBefore (nth at 1) (nth at 0))) "the flexible entry starts after the older one")
        (is (not (.isBefore (nth at 2) (nth at 1))) "the younger codex entry starts after the flexible one"))
      (finally (spit gate "go") (e/close! g)))))

(deftest a-run-that-completes-before-it-is-registered-records-its-finish-time
  (let [g (e/engine {:execution-options {:binary fake}})]
    (try
      (with-redefs [clajent.core/start! (fn [& _] (doto (promise) (deliver {:status :completed :text "ok"})))
                    clajent.core/snapshot (constantly {})
                    clajent.core/cancel! (constantly true)]
        (dotimes [i 20]
          (let [{:keys [run]} (spawn g (str "now " i))]
            (e/wait g [run] {:timeout-ms 10000})
            (let [row (first (filter #(= run (:run %)) (e/runs g {:all-projects true})))]
              (is (= "finished" (:state row)))
              (is (string? (:finished-at row)) "the finish time is not lost to the registration race")))))
      (finally (e/close! g)))))

(deftest a-local-listing-reads-each-run-once
  (let [g (e/engine {:execution-options {:binary fake}})
        done (promise)
        ended (atom nil)
        session-of @#'e/session-of]
    (try
      (swap! g assoc-in [:runs "run-x"] {:id "run-x" :session-id "session-x" :done done :ended ended
                                         :started-at "2030-01-01T00:00:00Z"})
      ;; the run completes while the listing is under way, as finish! does it:
      ;; the finish time first, then the result
      (let [row (with-redefs [e/session-of (fn [& args]
                                             (when-not (realized? done)
                                               (reset! ended "2030-01-01T00:00:05Z")
                                               (deliver done {:status :completed}))
                                             (apply session-of args))]
                  (first (e/runs g {:all-projects true})))]
        (is (= "run-x" (:run row)))
        (is (= "finished" (:state row)))
        (is (= "2030-01-01T00:00:05Z" (:finished-at row)))
        (is (= "succeeded" (:outcome row))))
      (finally (swap! g update :runs dissoc "run-x") (e/close! g)))))

(deftest a-blocked-store-read-delays-only-cancellation
  (let [gate (str (gate-dir) "/gate")
        entered (promise)
        release (promise)
        s (wrapping (store/memory) {:runs (fn [_] (deliver entered true) @release [])})]
    (with-redefs [e/cancel-poll-ms 20]
      (let [g (e/engine {:store s :execution-options {:binary fake}})]
        (try
          (let [x (spawn g (str "gate " gate))]
            (is (true? (deref entered 5000 false)) "the poller is reading")
            (spit gate "go")
            (is (= "succeeded" (:outcome (done g x))) "a run completes while the read blocks")
            (is (= "finished" (:state (store/run s (:run x)))) "and is recorded")
            (let [closing (future (e/close! g))]
              (is (= {:cancelled 0 :unsettled [] :ledger []} (deref closing 5000 :blocked)) "close! settles")))
          (finally (spit gate "go") (deliver release true) (e/close! g)))))))

(deftest a-local-interrupt-cancels-before-recording-the-request
  (let [entered (promise)
        release (promise)
        s (wrapping (store/memory) {:request-cancel! (fn [& _] (deliver entered true) @release nil)})
        g (e/engine {:store s :execution-options {:binary fake}})]
    (try
      (let [x (spawn g "sleep 5")
            snap (e/interrupt g (:run x))]
        (is (= "confirmed" (:settlement snap)))
        (is (= "cancelled" (:outcome snap)))
        (is (true? (deref entered 5000 false)) "the write was attempted, and is still blocked"))
      (finally (deliver release true) (e/close! g)))))

(deftest a-request-stored-before-completion-keeps-the-result-and-the-request
  (let [gate (str (gate-dir) "/gate")
        s (store/memory)]
    ;; the poller does not act before the run completes
    (with-redefs [e/cancel-poll-ms 600000]
      (let [g (e/engine {:store s :execution-options {:binary fake}})]
        (try
          (let [x (spawn g (str "gate " gate))
                req (store/request-cancel! s (:run x) {:pid 1 :instance "other"})]
            (is (= "running" (:state (store/run s (:run x)))))
            (is (some? req))
            (spit gate "go")
            (let [snap (done g x)]
              (is (= "succeeded" (:outcome snap)))
              (is (= {:pid 1} (get-in snap [:cancellation :by])) "the snapshot shows who asked")
              (is (= (:id req) (get-in snap [:cancellation :id]))))
            (is (= req (:cancellation (store/run s (:run x)))) "the first request stays on the row")
            (is (= "finished" (:state (store/run s (:run x))))))
          (finally (spit gate "go") (e/close! g)))))))

;; Detached runs: review follow-ups

(defn- detached-over
  "An engine for detached runs over store s (which cannot be reopened, so the
  store is presented with a reopen specification), launching with launcher."
  [s launcher overrides]
  (e/engine {:store (wrapping s (merge {:reopen-spec (fn [] {:store :elsewhere})} overrides))
             :launcher launcher :execution-options {:binary fake}}))

(defn- starts
  "The number of provider starts recorded in events file f."
  [f]
  (if (.exists (io/file f))
    (count (filter #(.startsWith ^String % "start ") (line-seq (io/reader f))))
    0))

(defn- temp-file []
  (let [f (java.io.File/createTempFile "events" ".log")]
    (.delete f)
    (.deleteOnExit f)
    (.getPath f)))

(deftest nothing-undoes-a-launch-the-launcher-accepted
  (let [s (store/memory)
        launched (atom nil)
        g (detached-over s (fn [ref] (reset! launched ref) nil)
                         {:run (fn [rid] (if @launched (throw (ex-info "store down" {})) (store/run s rid)))})]
    (try
      (let [snap (e/spawn g {:provider "claude" :cwd cwd :prompt "x" :detached true})]
        (testing "the snapshot is built from local data"
          (is (= "starting" (:state snap)))
          (is (true? (:detached snap)))
          (is (= (:run @launched) (:run snap))))
        (testing "the session and the run are still there"
          (is (some? (store/session s (:session snap))))
          (is (= "starting" (:state (store/run s (:run snap)))))
          (is (= (:run snap) (:run (:holder (store/session s (:session snap))))))))
      (finally (e/close! g)))))

(deftest a-detached-spawn-cannot-be-queued
  (let [s (store/memory)
        calls (atom 0)
        g (detached-over s (fn [_] (swap! calls inc) nil) {})]
    (try
      (let [ex (refusal #(e/spawn g {:provider "claude" :cwd cwd :prompt "x" :detached true :queue true}))]
        (is (re-find #"cannot be queued" (ex-message ex))))
      (is (zero? @calls))
      (is (empty? (store/runs s {})))
      (is (empty? (:queue @g)))
      (finally (e/close! g)))))

(deftest a-run-cancelled-before-its-claim-is-never-started
  (let [s (store/memory)
        events (temp-file)
        refs (atom [])
        g (detached-over s #(swap! refs conj %) {})
        w (e/engine {:store s :execution-options {:binary fake}})]
    (try
      (let [snap (e/spawn g {:provider "claude" :cwd cwd :prompt (str "events " events) :detached true})
            {:keys [run token]} (first @refs)]
        (is (some? (store/request-cancel! s run {:pid 1})))
        (is (nil? (e/claim-detached! w run token)))
        (let [final (e/inspect g run)]
          (is (= "finished" (:state final)))
          (is (= "cancelled" (:outcome final))))
        (is (nil? (:holder (store/session s (:session snap)))))
        (is (zero? (starts events))))
      (finally (e/close! g) (e/close! w)))))

(deftest a-worker-checks-for-cancellation-right-after-claiming
  (let [s (store/memory)
        events (temp-file)
        refs (atom [])
        g (detached-over s #(swap! refs conj %) {})
        ;; the request arrives just after the claim
        w (e/engine {:store (wrapping s {:claim-launch! (fn [rid token owner]
                                                          (let [spec (store/claim-launch! s rid token owner)]
                                                            (store/request-cancel! s rid {:pid 1})
                                                            spec))})
                     :execution-options {:binary fake}})]
    (try
      (let [snap (e/spawn g {:provider "claude" :cwd cwd :prompt (str "events " events) :detached true})
            {:keys [run token]} (first @refs)
            spec (e/claim-detached! w run token)]
        (is (some? spec))
        (is (= :committed (e/run-detached! w spec)))
        (is (zero? (starts events)) "the provider was never started")
        (let [final (e/inspect g run)]
          (is (= "finished" (:state final)))
          (is (= "cancelled" (:outcome final))))
        (is (nil? (:holder (store/session s (:session snap))))))
      (finally (e/close! g) (e/close! w)))))

(deftest a-terminal-write-that-keeps-failing-is-bounded-and-never-reruns-the-provider
  (let [s (store/memory)
        events (temp-file)
        refs (atom [])
        writes (atom 0)
        g (detached-over s #(swap! refs conj %) {})
        w (e/engine {:store (wrapping s {:finish-run! (fn [_ _] (swap! writes inc) (throw (ex-info "store down" {})))})
                     :execution-options {:binary fake}})]
    (try
      (e/spawn g {:provider "claude" :cwd cwd :prompt (str "events " events) :detached true})
      (let [{:keys [run token]} (first @refs)
            spec (e/claim-detached! w run token)
            status (binding [*err* (java.io.StringWriter.)] (e/run-detached! w spec))]
        (is (= :not-committed status))
        (is (= e/finish-retries @writes) "a bounded number of tries")
        (is (= 1 (starts events)) "the provider ran once")
        (is (not= "finished" (:state (store/run s run))) "nothing was committed"))
      (finally (e/close! g) (e/close! w)))))

(deftest runs-summaries-say-which-runs-are-detached
  (let [s (store/memory)
        refs (atom [])
        g (detached-over s #(swap! refs conj %) {})]
    (try
      (let [snap (e/spawn g {:provider "claude" :cwd cwd :prompt "x" :detached true})]
        (is (true? (:detached (first (filter #(= (:run snap) (:run %)) (e/runs g {:all-projects true}))))))
        (is (= 1 (count (e/runs g {:all-projects true})))))
      (finally (e/close! g)))))

(deftest a-lane-write-failure-cannot-undo-an-accepted-launch
  (let [down (fn [& _] (throw (ex-info "store down" {})))
        out (fn [f] (binding [*err* (java.io.StringWriter.)] (f)))]
    (testing "a new lane: spawn still returns the run it started"
      (let [g (e/engine {:store (wrapping (store/memory) {:put-lane! down}) :execution-options {:binary fake}})]
        (try
          (let [snap (out #(spawn g "context 100" :affinity "lane"))]
            (is (some? (:run snap)))
            (is (= "succeeded" (:outcome (first (:runs (e/wait g [(:run snap)] {})))))))
          (finally (e/close! g)))))
    (testing "an existing lane: the follow-up's run is still returned"
      (let [g (e/engine {:store (wrapping (store/memory) {:bump-lane! (fn [& _] (throw (ex-info "store down" {})))})
                         :execution-options {:binary fake}})]
        (try
          (let [a (spawn g "context 100" :affinity "lane")
                _ (e/wait g [(:run a)] {})
                b (out #(spawn g "context 100" :affinity "lane"))]
            (is (= (:session a) (:session b)))
            (is (= "followed" (get-in b [:affinity :action]))))
          (finally (e/close! g)))))))

(defn- finished-by-a-failing-store
  "Spawn a detached run on g and run it on w, whose store fails finish-run!
  while down? is true. Returns the run id."
  [g w refs]
  (e/spawn g {:provider "claude" :cwd cwd :prompt "x" :detached true})
  (let [{:keys [run token]} (first @refs)
        spec (e/claim-detached! w run token)]
    (binding [*err* (java.io.StringWriter.)] (e/run-detached! w spec))
    run))

(deftest close-stops-the-ledger-sweeper
  (testing "a write still failing: the sweeper ends and close! reports the write"
    (let [s (store/memory)
          refs (atom [])
          g (detached-over s #(swap! refs conj %) {})
          w (e/engine {:store (wrapping s {:finish-run! (fn [_ _] (throw (ex-info "store down" {})))})
                       :execution-options {:binary fake}})]
      (try
        (let [run (finished-by-a-failing-store g w refs)
              sweeper (:sweeper @w)]
          (is (some? sweeper) "a persistent write failure started the sweeper")
          (is (.isAlive ^Thread sweeper))
          (is (.isDaemon ^Thread sweeper) "it never keeps the process alive")
          (let [report (e/close! w)]
            (is (not (.isAlive ^Thread sweeper)) "close! returns after the sweeper ended")
            (is (= [{:kind :finish :run run}] (:ledger report)))
            (is (= "running" (:state (store/run s run))) "the row is left for an owner check")))
        (finally (e/close! g) (e/close! w)))))
  (testing "a store that recovered before close!: the last attempt writes it"
    (let [s (store/memory)
          refs (atom [])
          down? (atom true)
          g (detached-over s #(swap! refs conj %) {})
          w (e/engine {:store (wrapping s {:finish-run! (fn [rid snap]
                                                         (if @down?
                                                           (throw (ex-info "store down" {}))
                                                           (store/finish-run! s rid snap)))})
                       :execution-options {:binary fake}})]
      (try
        (let [run (finished-by-a-failing-store g w refs)]
          (reset! down? false)
          (let [report (e/close! w)]
            (is (empty? (:ledger report)))
            (is (= "finished" (:state (store/run s run))))))
        (finally (e/close! g) (e/close! w)))))
  (testing "a blocked write: close! returns within its bounds and reports it"
    (let [s (store/memory)
          refs (atom [])
          gate (promise)
          blocking? (atom false)
          g (detached-over s #(swap! refs conj %) {})
          w (e/engine {:store (wrapping s {:finish-run! (fn [rid snap]
                                                         (if @blocking?
                                                           (do @gate (store/finish-run! s rid snap))
                                                           (throw (ex-info "store down" {}))))})
                       :execution-options {:binary fake}})]
      (try
        (with-redefs [e/interrupt-settle-ms 300]
          (let [run (finished-by-a-failing-store g w refs)]
            (reset! blocking? true)
            (let [t0 (System/currentTimeMillis)
                  report (e/close! w)]
              (is (< (- (System/currentTimeMillis) t0) 5000) "close! did not wait for the blocked write")
              (is (= [{:kind :finish :run run}] (:ledger report))))))
        (finally (deliver gate :go) (e/close! g) (e/close! w))))))

(deftest a-worker-returns-though-a-blocked-write-holds-its-store
  (let [s (store/memory)
        refs (atom [])
        gate (promise)
        blocking? (atom false)
        g (detached-over s #(swap! refs conj %) {})
        wrapped (wrapping s {:finish-run! (fn [rid snap]
                                            (if @blocking?
                                              (do @gate (store/finish-run! s rid snap))
                                              (do (reset! blocking? true) (throw (ex-info "store down" {})))))
                             ;; as SQLite's close! waits for the lock the blocked write holds
                             :close! (fn [] @gate nil)})]
    (try
      (e/spawn g {:provider "claude" :cwd cwd :prompt "x" :detached true})
      (let [{:keys [run token]} (first @refs)]
        (with-redefs [e/finish-retries 1
                      e/interrupt-settle-ms 200
                      clajent.mcp.worker/close-ms 200
                      store/reopen (fn [_] wrapped)
                      e/engine (let [real e/engine] (fn [opts] (real (assoc opts :execution-options {:binary fake}))))]
          (binding [*err* (java.io.StringWriter.)]
            (let [result (deref (future (clajent.mcp.worker/run! {:reopen {:store :elsewhere} :run run :token token}))
                                10000 ::blocked)]
              (is (not= ::blocked result) "the worker returned")
              (is (= :not-committed (:status result)))))))
      (finally (deliver gate :go) (e/close! g)))))

(deftest a-worker-whose-write-lands-at-close-reports-committed
  (let [s (store/memory)
        refs (atom [])
        down? (atom true)
        g (detached-over s #(swap! refs conj %) {})
        wrapped (wrapping s {:finish-run! (fn [rid snap]
                                            (if @down?
                                              ;; fails the run's one try, works for close!'s
                                              (do (reset! down? false) (throw (ex-info "store down" {})))
                                              (store/finish-run! s rid snap)))
                             :close! (fn [] nil)})]
    (try
      (e/spawn g {:provider "claude" :cwd cwd :prompt "x" :detached true})
      (let [{:keys [run token]} (first @refs)]
        (with-redefs [e/finish-retries 1
                      store/reopen (fn [_] wrapped)
                      e/engine (let [real e/engine] (fn [opts] (real (assoc opts :execution-options {:binary fake}))))]
          (binding [*err* (java.io.StringWriter.)]
            (let [{:keys [status]} (clajent.mcp.worker/run! {:reopen {:store :elsewhere} :run run :token token})]
              (is (= "finished" (:state (store/run s run))) "close! wrote the result")
              (is (= :committed status) "and the worker says so")))))
      (finally (e/close! g)))))
