(ns clajent.cli-init-test
  (:require [clajent.cli :as cli]
            [clajent.cli-support :refer [bbin-git-launcher bbin-launcher]]
            [clajent.cli.config]
            [clajent.cli.init :as init]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest cj-skills-document-the-sandbox-workaround
  (doseq [path ["skills/cj/SKILL.md" "plugin/cj/skills/cj/SKILL.md" "../README.md"]]
    (let [text (slurp path)]
      (is (str/includes? text "bb -Djava.io.tmpdir=\"$TMPDIR\" ~/.local/bin/cj doctor") path)
      (is (str/includes? text "ln -s \"$PWD/cj/bin/cj\" ~/.local/bin/cj") path)))
  (doseq [path ["skills/cj/SKILL.md" "plugin/cj/skills/cj/SKILL.md"]]
    (is (str/includes? (slurp path) "## Sandboxed shells") path)))

(deftest checkout-launcher-writes-no-temp-file
  ;; bin/cj works in sandboxes because bb reads bb.edn directly and has no
  ;; :deps to resolve into a temp file.
  (is (str/includes? (slurp "bin/cj") "exec bb --config \"$root/bb.edn\" -m clajent.cli"))
  (is (not (str/includes? (slurp "bin/cj") "$(readlink -f")))
  (is (not (contains? (edn/read-string (slurp "bb.edn")) :deps))))

(deftest parses-init-args
  (is (= {:dry-run? true :hosts #{:codex} :dir "/x"}
         (cli/parse-init-args ["--dry-run" "--host" "codex" "--dir" "/x"])))
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--nope"]))))))

(defn- fake-host!
  "A host CLI that logs its argv and answers the two listing commands from files."
  [dir host-name marketplaces plugins]
  (let [log (str dir "/" host-name ".log")]
    (write! dir (str host-name "-marketplaces.json") marketplaces)
    (write! dir (str host-name "-plugins.json") plugins)
    (doto (io/file (write! dir host-name
                           (str "#!/bin/sh\necho \"$*\" >> '" log "'\n"
                                "case \"$*\" in\n"
                                "  'plugin marketplace list --json') cat '" dir "/" host-name "-marketplaces.json';;\n"
                                "  'plugin list --json') cat '" dir "/" host-name "-plugins.json';;\n"
                                "esac\n")))
      (.setExecutable true))
    {:binary (str dir "/" host-name) :log #(str/split-lines (slurp log))}))

(deftest init-installs-then-updates
  (with-directory
    (fn [dir]
      (let [data (str dir "/data")
            claude (fake-host! dir "claude" "[]" "[]")
            codex (fake-host! dir "codex" "{\"marketplaces\":[]}" "{}")
            opts {:dir data :hosts #{:claude :codex}
                  :binaries {:claude (:binary claude) :codex (:binary codex)}}]
        (testing "dry run writes and runs nothing"
          (is (:dry-run? (init/init! (assoc opts :dry-run? true))))
          (is (not (.exists (io/file data)))))
        (testing "first install adds the marketplace and installs"
          (let [report (init/init! opts)]
            (is (= {:claude :ok :codex :ok} (update-vals (:results report) :status)))
            (is (.isFile (io/file data "cj/skills/cj/SKILL.md")))
            (is (.isFile (io/file data ".cj-install.edn")))
            (is (= ["plugin marketplace list --json"
                    (str "plugin marketplace add " data " --scope user")
                    "plugin list --json"
                    "plugin install cj@cj-local --scope user"]
                   ((:log claude))))
            (is (= ["plugin marketplace list --json"
                    (str "plugin marketplace add " data)
                    "plugin add cj@cj-local"]
                   ((:log codex))))))
        (testing "second install refreshes and updates"
          (spit (str dir "/claude-marketplaces.json") (str "[{\"name\":\"cj-local\",\"path\":\"" data "\"}]"))
          (spit (str dir "/claude-plugins.json") "[{\"id\":\"cj@cj-local\"}]")
          (spit (str dir "/claude.log") "")
          (init/init! (assoc opts :hosts #{:claude}))
          (is (= ["plugin marketplace list --json"
                  "plugin marketplace update cj-local"
                  "plugin list --json"
                  "plugin update cj@cj-local --scope user"]
                 (remove str/blank? ((:log claude))))))
        (testing "a marketplace registered elsewhere is reported, not replaced"
          (spit (str dir "/codex-marketplaces.json") "{\"marketplaces\":[{\"name\":\"cj-local\",\"root\":\"/elsewhere\"}]}")
          (let [result (get-in (init/init! (assoc opts :hosts #{:codex})) [:results :codex])]
            (is (= :failed (:status result)))
            (is (= :host-conflict (get-in result [:data :kind])))))))))

(deftest classifies-bbin-launchers
  (with-directory
    (fn [dir]
      (doseq [root [(str dir "/gitlibs/libs/clajent/d0ebda6")
                    (str dir "/with space")
                    (str dir "/it's")
                    (str dir "/say \"cj\"")]
              [label launcher] [["local" bbin-launcher] ["git" bbin-git-launcher]]]
        (testing (str label " install from " root)
          (.mkdirs (io/file root))
          (write! dir "bin/cj" (launcher root))
          (is (= :bbin (init/launcher-kind (str dir "/bin/cj") root)))
          (is (= :bbin-other-root (init/launcher-kind (str dir "/bin/cj") (str dir "/elsewhere")))))
        (testing (str "launcher-script passes " root "/bb.edn to bb as one argument")
          (let [script (str/replace (init/launcher-script root) "exec bb" "printf '%s\\n'")
                {:keys [out exit]} (sh/sh "bash" "-c" script "cj" "a b")]
            (is (= 0 exit))
            (is (= ["--config" (str root "/bb.edn") "-m" "clajent.cli" "a b"] (str/split-lines out))))
          (write! dir "bin/cj" (init/launcher-script root))
          (is (= :cj (init/launcher-kind (str dir "/bin/cj") root))))))))

(deftest unreadable-launcher-is-reported
  (with-directory
    (fn [dir]
      (let [launcher (io/file dir "bin/cj")]
        (write! dir "bin/cj" "#!/bin/sh\n")
        (.setReadable launcher false false)
        (when-not (.canRead launcher)
          (is (= :failed (:action (:launcher (init/init! {:dir (str dir "/data") :hosts #{} :dry-run? true
                                                          :launcher (str launcher)}))))))
        (.setReadable launcher true false)))))

(deftest init-replaces-bbin-launcher
  (with-directory
    (fn [dir]
      (let [root (str (skills/source-root))
            launcher (str dir "/bin/cj")
            opts {:dir (str dir "/data") :hosts #{} :launcher launcher}]
        (write! dir "bin/cj" (bbin-launcher root))
        (testing "dry run reports the replacement without writing"
          (is (= {:path launcher :source-root root :previous :bbin :action :would-replace}
                 (:launcher (init/init! (assoc opts :dry-run? true)))))
          (is (= (bbin-launcher root) (slurp launcher))))
        (testing "bbin's launcher for this source root is replaced"
          (is (= :replaced (:action (:launcher (init/init! opts)))))
          (is (= (init/launcher-script root) (slurp launcher)))
          (is (str/includes? (slurp launcher) (str "exec bb --config '" root "/bb.edn' -m clajent.cli \"$@\"")))
          (is (.canExecute (io/file launcher)))
          (is (= ["cj"] (vec (.list (io/file dir "bin"))))))
        (testing "the launcher cj init wrote before cj moved into cj/ is replaced"
          (let [checkout (str (.getParentFile (io/file root)))]
            (write! dir "bin/cj" (init/launcher-script checkout))
            (is (= :cj-before-move (init/launcher-kind launcher root)))
            (is (= {:path launcher :source-root root :previous :cj-before-move :action :replaced}
                   (:launcher (init/init! opts))))
            (is (= (init/launcher-script root) (slurp launcher)))
            (is (= :other (init/launcher-kind launcher (str dir "/not-cj")))
                "only for a source root named cj, under the checkout the old launcher ran")))
        (testing "an already replaced launcher is kept"
          (is (= {:path launcher :source-root root :kind :cj :action :kept}
                 (:launcher (init/init! opts)))))
        (testing "other launchers are left alone"
          (write! dir "bin/cj" (bbin-launcher "/elsewhere"))
          (is (= :bbin-other-root (:kind (:launcher (init/init! opts)))))
          (is (= (bbin-launcher "/elsewhere") (slurp launcher)))
          (write! dir "bin/cj" "#!/bin/sh\necho mine\n")
          (is (= :other (:kind (:launcher (init/init! opts)))))
          (io/delete-file launcher)
          (write! dir "checkout/bin/cj" (bbin-launcher root))
          (java.nio.file.Files/createSymbolicLink (.toPath (io/file launcher))
                                                  (.toPath (io/file dir "checkout/bin/cj"))
                                                  (make-array java.nio.file.attribute.FileAttribute 0))
          (is (= :symlink (:kind (:launcher (init/init! opts)))))
          (is (= (bbin-launcher root) (slurp launcher))))))))

(deftest init-refuses-unmanaged-directories
  (with-directory
    (fn [dir]
      (write! dir "data/keep.txt" "mine")
      (is (= :unmanaged-dir (:kind (error-data #(init/init! {:dir (str dir "/data") :hosts #{}})))))
      (is (.isFile (io/file dir "data/keep.txt"))))))

(deftest init-args-are-checked
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--host" "vim"])))))
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--host"])))))
  (is (= :invalid-input (:kind (error-data #(cli/parse-init-args ["--dir"]))))))

(deftest init-checks-before-writing
  (with-directory
    (fn [dir]
      (let [data (str dir "/data")]
        (is (= :missing-host (:kind (error-data #(init/init! {:dir data :hosts #{:claude}
                                                               :binaries {:claude (str dir "/absent")}})))))
        (is (not (.exists (io/file data))))
        (write! dir "plain-file" "keep")
        (is (= :unmanaged-dir (:kind (error-data #(init/init! {:dir (str dir "/plain-file") :hosts #{}})))))
        (is (= "keep" (slurp (io/file dir "plain-file"))))))))

(deftest doctor-reports-state
  (let [report (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                             init/sign-in-status (constantly {:signed-in? true})]
                 (init/doctor (.getCanonicalPath (io/file (System/getProperty "user.dir") ".."))))]
    (is (= #{:bb-version :source-root :tools :plugin :skills :recipes :capabilities :config :recall :src :warnings :auth
             :project}
           (set (keys report))))
    (is (true? (get-in report [:project :check-recipe?])) "this repository has .cj/recipes/check.clj")
    (is (contains? (:recall report) :zstd))
    (is (every? #(contains? (get-in report [:recall :index]) %) [:pod :path :exists?]))
    (is (= #{:built-in :user :project} (set (keys (get-in report [:config :layers])))))
    (is (get-in report [:config :layers :built-in :exists?]))
    (is (contains? (:config report) :default-provider))
    (is (= #{:user :project} (set (keys (:src report)))))
    (is (every? #(contains? % :exists?) (vals (:src report))))
    (is (some #{"review-pr"} (:recipes report)))
    (is (map? (:capabilities report)))
    (is (every? set? (vals (:capabilities report))))
    (is (some #{"run"} (:skills report)))))

(deftest doctor-warns-about-invalid-capabilities
  (with-directory
    (fn [dir]
      (write! dir ".cj/recipes/bad-caps.clj" "(ns cj.project.bad-caps \"Bad.\" {:cj/capabilities [:read]})\n")
      (let [report (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                                 init/which (constantly nil)
                                 skills/config-dir (constantly (io/file dir "no-user"))]
                     (init/doctor dir))
            warnings (filterv #(= :invalid-capabilities (:kind %)) (:warnings report))]
        (is (some #{"bad-caps"} (:recipes report)))
        (is (not (contains? (:capabilities report) "bad-caps")) "an invalid declaration is not listed")
        (is (= #{:read} (get-in report [:capabilities "ask"])))
        (is (= ["bad-caps"] (mapv :recipe warnings)))
        (is (str/ends-with? (:path (first warnings)) ".cj/recipes/bad-caps.clj"))))))

(deftest doctor-reports-provider-sign-in
  (with-directory
    (fn [dir]
      (let [calls (atom [])
            doctor (fn [tools statuses]
                     (with-redefs [clajent.cli.config/codex-config-file (constantly (io/file "/nonexistent/codex.toml"))
                                   init/which (fn [t] (get tools t))
                                   init/sign-in-status (fn [binary args _ _]
                                                         (swap! calls conj (into [binary] args))
                                                         (get statuses binary))]
                       (init/doctor dir)))
            report (doctor {"claude" "/bin/claude" "codex" "/bin/codex"}
                           {"/bin/claude" {:signed-in? false :exit 1} "/bin/codex" {:signed-in? true}})]
        (is (= #{["/bin/claude" "auth" "status"] ["/bin/codex" "login" "status"]} (set @calls))
            "each CLI's own login status command runs from the binary on PATH")
        (is (= {"claude" {:signed-in? false :exit 1 :command "claude auth status" :login "claude auth login"}
                "codex" {:signed-in? true :command "codex login status" :login "codex login"}}
               (:auth report)))
        (is (= [{:kind :provider-not-signed-in :provider "claude" :hint "claude auth login"}]
               (filterv #(= :provider-not-signed-in (:kind %)) (:warnings report))))
        (reset! calls [])
        (let [report (doctor {"codex" "/bin/codex"} {"/bin/codex" {:signed-in? true}})]
          (is (= ["codex"] (keys (:auth report))) "a provider not on PATH is not checked")
          (is (= [["/bin/codex" "login" "status"]] @calls))
          (is (not-any? #(= :provider-not-signed-in (:kind %)) (:warnings report))))
        (let [report (doctor {"codex" "/bin/codex"} {"/bin/codex" {:signed-in? :unknown :error "no exit"}})]
          (is (= :unknown (get-in report [:auth "codex" :signed-in?])))
          (is (= [{:kind :provider-sign-in-unknown :provider "codex" :hint "Run codex login status to check."}]
                 (filterv #(#{:provider-not-signed-in :provider-sign-in-unknown} (:kind %)) (:warnings report)))
              "an undetermined sign-in does not ask the user to log in"))))))

(deftest sign-in-status-follows-the-status-exit
  (with-directory
    (fn [dir]
      (write! dir "status" "#!/bin/sh\nif [ \"$1\" = hang ]; then exec sleep 30; fi\nexit \"$1\"\n")
      (.setExecutable (io/file dir "status") true)
      (let [bin (str dir "/status")]
        (is (= {:signed-in? true} (init/sign-in-status bin ["0"] dir 5000)))
        (is (= {:signed-in? false :exit 1} (init/sign-in-status bin ["1"] dir 5000)))
        (is (= :unknown (:signed-in? (init/sign-in-status (str dir "/absent") ["0"] dir 5000)))
            "a binary that cannot start is unknown, not signed out")
        (let [start (System/nanoTime)
              result (init/sign-in-status bin ["hang"] dir 200)]
          (is (= :unknown (:signed-in? result)) "a status command that does not exit is unknown")
          (is (< (- (System/nanoTime) start) 5000000000) "the wait is bounded"))
        (is (= :invalid-input (:kind (error-data #(init/sign-in-status bin ["0"] (str dir "/absent") 5000))))
            "an invalid cwd is an error, not a sign-in result")))))
