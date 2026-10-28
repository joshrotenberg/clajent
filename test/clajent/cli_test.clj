(ns clajent.cli-test
  (:require [clajent.cli :as cli]
            [clajent.cli.init :as init]
            [clajent.cli.skills :as skills]
            [clajent.tools-test-support :refer [with-directory write! error-data]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- skill! [root skill-name description main]
  (write! root (str skill-name "/SKILL.md")
          (str "---\nname: " skill-name "\ndescription: " description "\n---\n\n# " skill-name "\n"))
  (when main (write! root (str skill-name "/main.clj") main)))

(deftest parses-frontmatter
  (is (= {:name "x" :description "Does a thing: well"}
         (skills/parse-frontmatter "---\nname: x\ndescription: \"Does a thing: well\"\n---\nbody")))
  (is (= {} (skills/parse-frontmatter "# no frontmatter"))))

(deftest later-layers-override-earlier-ones
  (with-directory
    (fn [dir]
      (skill! (str dir "/a") "shared" "from a" nil)
      (skill! (str dir "/a") "only-a" "a only" nil)
      (skill! (str dir "/b") "shared" "from b" "(ns t.shared)\n(defn -main [& _] :b)")
      (skill! (str dir "/b") "eval" "reserved" nil)
      (.mkdirs (io/file dir "b" "no-doc"))
      (let [found (skills/discover-layers [[:built-in (io/file dir "a")]
                                           [:project (io/file dir "b")]
                                           [:user (io/file dir "missing")]])]
        (is (= ["only-a" "shared"] (mapv :name found)))
        (is (= {:description "from b" :layer :project :runnable? true}
               (select-keys (second found) [:description :layer :runnable?])))))))

(deftest runs-a-skill-main
  (with-directory
    (fn [dir]
      (skill! dir "echo" "echo" "(ns t.echo-skill)\n(defn -main [& args] {:args (vec args)})")
      (skill! dir "bad" "bad" "(def x 1)")
      (let [found (skills/discover-layers [[:project (io/file dir)]])
            by-name (into {} (map (juxt :name identity)) found)]
        (is (= {:args ["1" "two"]} (skills/run-skill (by-name "echo") ["1" "two"])))
        (is (= :invalid-skill (:kind (error-data #(skills/run-skill (by-name "bad") [])))))))))

(deftest built-in-skills-are-present
  (let [found (skills/discover-layers [[:built-in (io/file (skills/source-root) "skills")]])]
    (is (= ["cj" "review-pr" "work-issue"] (mapv :name found)))
    (is (every? :description found))))

(deftest evaluates-forms-with-aliases
  (is (= 3 (cli/eval-forms "(def x 1) (+ x 2)")))
  (is (= "a-b" (cli/eval-forms "(str/join \"-\" [\"a\" \"b\"])")))
  (is (fn? (cli/eval-forms "git/status"))))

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

(deftest init-refuses-unmanaged-directories
  (with-directory
    (fn [dir]
      (write! dir "data/keep.txt" "mine")
      (is (= :unmanaged-dir (:kind (error-data #(init/init! {:dir (str dir "/data") :hosts #{}})))))
      (is (.isFile (io/file dir "data/keep.txt"))))))
