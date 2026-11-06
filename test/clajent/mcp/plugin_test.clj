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
             "kit/skills/kit/SKILL.md" ".kit-plugin"}
           (set (keys files))))
    (testing "the server runs the kit's mcp task, with the project named for it"
      (is (= "bb" (server "command")))
      (is (= ["--config" "/home/me/.config/kit/bb.edn" "mcp"] (server "args")))
      (is (= {"X" "1"} (server "env")) "no project variable, which could name a spare folder"))
    (testing "the marketplace lists the plugin from its subdirectory"
      (is (= [["kit" "./kit"]] (map (juxt #(get % "name") #(get % "source"))
                                    (get (json/read-str (files ".claude-plugin/marketplace.json")) "plugins")))))
    (is (str/starts-with? (files "kit/skills/kit/SKILL.md") "---\nname: kit\n"))
    (testing "the skill names no recipe and points at the profiles"
      (is (not (re-find #"review" (files "kit/skills/kit/SKILL.md"))))
      (is (re-find #"clajent-mcp://profiles" (files "kit/skills/kit/SKILL.md"))))
    (testing "the skill names the kit's file for adding a recipe"
      (is (str/includes? (files "kit/skills/kit/SKILL.md") "`/home/me/.config/kit/bb.edn`")))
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
