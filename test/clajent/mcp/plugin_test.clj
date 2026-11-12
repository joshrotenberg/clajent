(ns clajent.mcp.plugin-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.mcp.plugin :as pl]))

(deftest plugin-files
  (let [files (pl/plugin-files {:kit "/home/me/.config/kit/bb.edn" :author "me" :env {"X" "1"}})
        server (get-in (json/read-str (files "kit/.mcp.json")) ["mcpServers" "kit"])]
    (is (= #{".claude-plugin/marketplace.json" "kit/.claude-plugin/plugin.json" "kit/.mcp.json"
             ".agents/plugins/marketplace.json" "kit/.codex-plugin/plugin.json"
             ".kit-plugin"}
           (set (keys files)))
        "a kit without a skills/ directory gets no skills")
    (testing "the server runs the kit's mcp task, with the project named for it"
      (is (= "bb" (server "command")))
      (is (= ["--config" "/home/me/.config/kit/bb.edn" "mcp"] (server "args")))
      (is (= {"X" "1"} (server "env")) "no project variable, which could name a spare folder"))
    (testing "the marketplace lists the plugin from its subdirectory"
      (is (= [["kit" "./kit"]] (map (juxt #(get % "name") #(get % "source"))
                                    (get (json/read-str (files ".claude-plugin/marketplace.json")) "plugins")))))
    (testing "names and the kit path are checked"
      (is (= ["--config" "/k/bb.edn" "mcp"]
             (get-in (json/read-str ((pl/plugin-files {:kit "/k/bb.edn" :name "tools"}) "tools/.mcp.json"))
                     ["mcpServers" "tools" "args"])))
      (is (thrown-with-msg? Exception #"absolute" (pl/plugin-files {:kit "bb.edn"}))))))

(deftest writing
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "plugin" (make-array java.nio.file.attribute.FileAttribute 0)))
        target (io/file dir "kit-plugin")]
    (pl/write! (str target) {:kit "/k/bb.edn"})
    (is (.isFile (io/file target "kit/.mcp.json")))
    (testing "rewriting replaces what it wrote"
      (spit (io/file target "kit/stale.txt") "old")
      (pl/write! (str target) {:kit "/k/bb.edn"})
      (is (not (.exists (io/file target "kit/stale.txt")))))
    (testing "a directory it did not write is refused"
      (let [other (io/file dir "mine")]
        (io/make-parents (io/file other "keep.txt"))
        (spit (io/file other "keep.txt") "mine")
        (is (thrown-with-msg? Exception #"not written" (pl/write! (str other) {:kit "/k/bb.edn"})))
        (is (.exists (io/file other "keep.txt")))))))

(deftest skills-come-from-the-kits-skills-directory
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "kit" (make-array java.nio.file.attribute.FileAttribute 0)))
        kit (str (io/file dir "bb.edn"))]
    (io/make-parents (io/file dir "skills/kit/SKILL.md"))
    (spit (io/file dir "skills/kit/SKILL.md") "---\nname: kit\n---\nThe {{name}} server, from {{kit}}; {{since}} stays.\n")
    (io/make-parents (io/file dir "skills/kit-recipes/notes.txt"))
    (spit (io/file dir "skills/kit-recipes/notes.txt") "left as {{kit}}")
    (let [files (pl/plugin-files {:kit kit :name "tools"})]
      (testing "every file under skills/ lands in the plugin, placeholders filled in SKILL.md only"
        (is (= (str "---\nname: kit\n---\nThe tools server, from " kit "; {{since}} stays.\n")
               (files "tools/skills/kit/SKILL.md")))
        (is (= "left as {{kit}}" (files "tools/skills/kit-recipes/notes.txt"))))
      (testing "both hosts get a marketplace and a manifest pointing at the same skills and server"
        (is (= "./tools" (get-in (json/read-str (files ".agents/plugins/marketplace.json")) ["plugins" 0 "source" "path"])))
        (is (= ["./skills/" "./.mcp.json"]
               ((juxt #(get % "skills") #(get % "mcpServers")) (json/read-str (files "tools/.codex-plugin/plugin.json")))))))))

(deftest the-version-follows-the-files
  (let [v (fn [opts] (pl/plugin-version (pl/plugin-files (merge {:kit "/k/bb.edn" :author "me"} opts))))
        skills {"kit/SKILL.md" "---\nname: kit\n---\none\n"}]
    (is (re-matches #"0\.0\.1\+[0-9a-f]{12}" (v {:skills skills})))
    (is (= (v {:skills skills}) (v {:skills skills})) "the same files, the same version")
    (is (not= (v {:skills skills}) (v {:skills (assoc skills "kit/SKILL.md" "---\nname: kit\n---\ntwo\n")}))
        "a changed skill changes it")
    (is (not= (v {}) (v {:kit "/other/bb.edn"})) "so does another kit")
    (testing "every manifest carries it"
      (let [files (pl/plugin-files {:kit "/k/bb.edn" :skills skills})
            version (pl/plugin-version files)]
        (is (= version (get (json/read-str (files "kit/.codex-plugin/plugin.json")) "version")))
        (is (= version (get-in (json/read-str (files ".claude-plugin/marketplace.json")) ["plugins" 0 "version"])))))
    (is (= "2.0.0" (v {:version "2.0.0"})) "a version given is used as is")
    (testing "a config digest is part of what the version follows"
      (is (= (v {:skills skills :config-digest "abc"}) (v {:skills skills :config-digest "abc"}))
          "the same files and digest, the same version")
      (is (not= (v {:skills skills :config-digest "abc"}) (v {:skills skills :config-digest "abd"}))
          "another digest, another version")
      (is (not= (v {:skills skills}) (v {:skills skills :config-digest "abc"})))
      (is (= (v {:skills skills}) (v {:skills skills :config-digest nil})) "no digest is as before"))))

(def ^:private fake-host
  "A stand-in for `claude` and `codex` that logs each call and keeps the
  marketplace and plugin it was given in files under FAKE_DIR."
  "#!/bin/sh
host=$(basename \"$0\"); st=\"$FAKE_DIR/$host\"
echo \"$host $*\" >> \"$FAKE_DIR/log\"
version() { grep -o '\"version\":\"[^\"]*\"' \"$(cat \"$st.mk\")/kit/.claude-plugin/plugin.json\"; }
case \"$*\" in
  'plugin marketplace list --json')
    if [ -f \"$st.mk\" ]; then printf '[{\"name\":\"kit-local\",\"path\":\"%s\"}]' \"$(cat \"$st.mk\")\"; else echo '[]'; fi;;
  'plugin list --json')
    if [ -f \"$st.pl\" ]; then echo '[{\"id\":\"kit@kit-local\"}]'; else echo '[]'; fi;;
  'plugin marketplace add '*) printf '%s' \"$4\" > \"$st.mk\";;
  'plugin marketplace remove '*) rm -f \"$st.mk\";;
  'plugin install '*|'plugin add '*) touch \"$st.pl\"; version > \"$st.ver\";;
  'plugin update '*)
    if [ \"$(version)\" = \"$(cat \"$st.ver\")\" ]; then echo '{\"updateOutcome\":\"up_to_date\"}'
    else version > \"$st.ver\"; echo '{\"updateOutcome\":\"updated\"}'; fi;;
  'plugin uninstall '*|'plugin remove '*) rm -f \"$st.pl\";;
esac
")

(deftest installing-updating-and-removing
  (let [tmp (fn [prefix] (.toFile (java.nio.file.Files/createTempDirectory prefix (make-array java.nio.file.attribute.FileAttribute 0))))
        bin (tmp "bin")
        state (tmp "state")
        kit-dir (tmp "kit")
        commands (into {} (for [host [:claude :codex]
                                :let [f (io/file bin (name host))]]
                            (do (spit f fake-host) (.setExecutable f true) [host (str f)])))
        opts {:dir (str (io/file kit-dir "plugin")) :kit (str (io/file kit-dir "bb.edn"))
              :commands commands :host-env {"FAKE_DIR" (str state)}}
        log-lines (fn [] (let [f (io/file state "log")]
                           (if (.exists f) (str/split-lines (slurp f)) [])))
        clear-log! #(io/delete-file (io/file state "log") true)
        changes (fn [] (remove #(re-find #"list --json$" %) (log-lines)))
        first-run (pl/install! opts)
        dir (:dir first-run)]
    (is (= [[:claude :installed] [:codex :installed]] (map (juxt :host :action) (:hosts first-run))))
    (is (re-matches #"0\.0\.1\+[0-9a-f]{12}" (:version first-run)))
    (is (= [(str "claude plugin marketplace add " dir " --scope user")
            "claude plugin install kit@kit-local --scope user"
            (str "codex plugin marketplace add " dir)
            "codex plugin add kit@kit-local"]
           (changes)))
    (is (str/includes? (pl/report first-run) "claude: installed kit@kit-local"))
    (testing "a second install updates in place, with no uninstall"
      (clear-log!)
      (let [again (pl/install! opts)]
        (is (= [[:claude :current] [:codex :updated]] (map (juxt :host :action) (:hosts again)))
            "nothing changed, so Claude Code's copy is current")
        (is (= ["claude plugin marketplace update kit-local"
                "claude plugin update kit@kit-local --scope user --json"
                "codex plugin add kit@kit-local"]
               (changes))))
      (let [edited (pl/install! (assoc opts :description "changed"))]
        (is (not= (:version first-run) (:version edited)))
        (is (= :updated (:action (first (:hosts edited)))) "changed files reach Claude Code")))
    (is (= {:dir (:dir opts) :claude {:marketplace dir :plugin true} :codex {:marketplace dir :plugin true}}
           (pl/status opts)))
    (testing "uninstall removes each host's plugin and marketplace, and the directory"
      (clear-log!)
      (pl/uninstall! opts)
      (is (= ["claude plugin uninstall kit@kit-local" "claude plugin marketplace remove kit-local"
              "codex plugin remove kit@kit-local" "codex plugin marketplace remove kit-local"]
             (changes)))
      (is (not (.exists (io/file (:dir opts)))))
      (is (= {:dir nil :claude {:marketplace nil :plugin false} :codex {:marketplace nil :plugin false}}
             (pl/status opts))))))
