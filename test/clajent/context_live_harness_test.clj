(ns clajent.context-live-harness-test
  "The test:live:context support code, with the provider double and stand-in
  config directories; never a real provider or the user's own config."
  (:require [clajent.context-live-support :as context]
            [clajent.live-support :as live]
            [clajent.process-test :as fixture]
            [clajent.tools-test-support :refer [with-directory write!]]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest the-live-gate-precedes-placing-markers
  (with-redefs [live/live-enabled? (constantly false)
                context/claude-sources! (fn [& _] (throw (AssertionError. "Must not place markers")))
                context/codex-sources! (fn [& _] (throw (AssertionError. "Must not place markers")))]
    (doseq [provider [:claude :codex] mode [:ambient :hermetic]]
      (is (= :live-tests-disabled
             (try (context/run-turn! provider mode) (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))))

(defn- slug [cwd] (str/replace cwd #"[^A-Za-z0-9]" "-"))

(deftest claude-sources-remove-only-what-they-place
  (with-directory
    (fn [dir]
      (let [config (str dir "/claude")
            mine (write! config "rules/mine.md" "The user's rule.")
            cwd (str dir "/cwd")
            _ (.mkdirs (io/file cwd))
            {:keys [markers cleanup]} (context/claude-sources! cwd config "t1")
            project (io/file config "projects" (slug cwd))]
        (is (= (context/markers :claude "t1") markers))
        (doseq [[k file] {:project (io/file cwd "CLAUDE.md")
                          :project-dot (io/file cwd ".claude" "CLAUDE.md")
                          :user-rule (io/file config "rules" "clajent-live-t1.md")
                          :skill (io/file config "skills" "clajent-live-t1" "SKILL.md")
                          :memory (io/file project "memory" "MEMORY.md")}]
          (is (str/includes? (slurp file) (get markers k)) (name k)))
        (spit (io/file project "session.jsonl") "{}")
        (cleanup)
        (is (= "The user's rule." (slurp mine)))
        (is (= ["mine.md"] (vec (.list (io/file config "rules")))) "an existing directory keeps its own files")
        (is (not (.exists (io/file config "skills"))) "directories it created are removed")
        (is (not (.exists (io/file project "memory"))))
        (is (.isFile (io/file project "session.jsonl"))
            "a file something else wrote in a directory it created is kept, and so is the directory")
        (testing "a failure partway removes what was placed"
          (let [cwd (str dir "/cwd2")
                existing (write! config (str "projects/" (slug cwd) "/memory/MEMORY.md") "Existing memory.")]
            (.mkdirs (io/file cwd))
            (is (thrown? clojure.lang.ExceptionInfo (context/claude-sources! cwd config "t2")))
            (is (not (.exists (io/file config "rules" "clajent-live-t2.md"))))
            (is (not (.exists (io/file config "skills"))))
            (is (= "Existing memory." (slurp existing)))))))))

(defn- answer [house markers]
  {"house_marker" house "markers" (vec markers) "home" (System/getenv "HOME") "live_tests" ""})

(defn- recorded [cwd]
  (json/read-str (slurp (io/file cwd "context.json"))))

(deftest turns-run-through-the-support-code
  (with-redefs [live/live-enabled? (constantly true)]
    (with-directory
      (fn [dir]
        (let [token "t3"
              house (context/house-marker token)
              config (str dir "/claude")
              auth (write! dir "codex/auth.json" "{}")
              home (str dir "/home")
              mine (write! home ".agents/skills/mine/SKILL.md" "---\nname: mine\n---\n")
              run (fn [provider mode cwd]
                    (context/run-turn! provider mode {:cwd cwd :claude-config config :codex-auth auth :home home
                                                      :binary fixture/fixture-binary :token token}))]
          (testing "Claude, hermetic: only the house marker passes; a reported marker is found"
            (fixture/with-fixture [cwd {"data" (answer house [house])}]
              (let [r (run :claude :hermetic cwd)]
                (is (= :completed (:status r)))
                (is (true? (:house-marker-ok? r)))
                (is (= [] (:found r)))
                (is (= [] (:other-markers r)))
                (is (true? (:home-ok? r)))
                (is (= :hermetic (get-in r [:context :mode])))
                (is (.isFile (io/file cwd "CLAUDE.md")) "the project markers are in the turn's cwd")))
            (fixture/with-fixture [cwd {"data" (answer house [house (:memory (context/markers :claude token))])}]
              (is (= [:memory] (:found (run :claude :hermetic cwd))))))
          (testing "Claude, ambient: the control reports what it did not see"
            (fixture/with-fixture [cwd {"data" (answer "" (vals (context/markers :claude token)))}]
              (let [r (run :claude :ambient cwd)]
                (is (= [] (:missing r)))
                (is (true? (:house-marker-ok? r)))
                (is (= {:mode :ambient} (:context r)))))
            (fixture/with-fixture [cwd {"data" (answer "" [(:project (context/markers :claude token))])}]
              (is (= [:project-dot :user-rule :skill :memory] (:missing (run :claude :ambient cwd))))))
          (testing "Claude, hermetic with the user's settings: the user source loads, the house marker passes"
            (fixture/with-fixture [cwd {"data" (answer house [house])}]
              (let [r (run :claude :hermetic-user cwd)
                    argv (get (json/read-str (slurp (io/file cwd "seen.json"))) "argv")]
                (is (true? (:house-marker-ok? r)))
                (is (= [] (:found r)))
                (is (= #{:user-settings} (get-in r [:context :keep])))
                (is (= "user" (second (drop-while #(not= "--setting-sources" %) argv)))))))
          (is (not (.exists (io/file config "skills"))) "the stand-in config directory is cleaned up")
          (testing "Codex, hermetic: the generated home links the stand-in's auth.json and carries only the house rules"
            (fixture/with-fixture [cwd {"record_context" true "data" (answer house [house])}]
              (let [r (run :codex :hermetic cwd)
                    {:strs [codex_home]} (recorded cwd)
                    agents (get-in codex_home ["AGENTS.md" "text"])]
                (is (= :completed (:status r)) (pr-str r))
                (is (true? (:house-marker-ok? r)))
                (is (str/includes? agents house))
                (is (not (str/includes? agents (:user-agents (context/markers :codex token)))))
                (is (not (contains? codex_home "skills")))
                (is (str/includes? (get-in codex_home ["auth.json" "link"]) "clajent-live-codex-source-"))
                (is (some #(str/includes? % (.getCanonicalPath (io/file cwd ".agents/skills/clajent-live/SKILL.md")))
                          (get (json/read-str (slurp (io/file cwd "seen.json"))) "argv"))
                    "the repository's skill is turned off"))))
          (testing "Codex, ambient: the control reads the stand-in home through the wrapper"
            (fixture/with-fixture [cwd {"record_context" true "data" (answer "" (vals (context/markers :codex token)))}]
              (let [r (run :codex :ambient cwd)
                    home (get-in (recorded cwd) ["env" "CODEX_HOME"])]
                (is (= :completed (:status r)) (pr-str r))
                (is (= [] (:missing r)))
                (is (str/includes? home "clajent-live-codex-source-"))
                (is (not (.exists (io/file home))) "the stand-in home is removed after the turn"))))
          (is (= ["mine"] (vec (.list (io/file home ".agents" "skills"))))
              "the user skill marker is removed and the user's own skills are kept")
          (is (.isFile (io/file mine)))
          (is (= "{}" (slurp auth)) "the linked auth.json is untouched"))))))
