(ns clajent.mcp-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clajent.core :as core]
            [clajent.mcp :as mcp]
            [clajent.mcp.engine]
            [clajent.mcp.recipe]
            [clajent.mcp.util :as u]
            [presa.client :as client]
            [presa.server]))

(def fake (.getCanonicalPath (io/file "test/fixtures/fake-claude")))
(def cwd (System/getProperty "user.dir"))

(defn- call [c tool args]
  (let [r (client/call-tool c tool args)]
    (if (get r "isError") {:error (client/text r)} (get r "structuredContent"))))

(deftest one-level-key-conversion
  (let [nested {"MY_VAR" "1" "settings" {"allowUnsandboxedCommands" false}}]
    (is (= {:native-options nested :output-schema [nested] :timeout-ms 10}
           (u/kebab-keys-one-level {"native_options" nested "output_schema" [nested] :timeout_ms 10})))))

(deftest saved-session-preserves-caller-owned-maps
  (let [[srv p] (mcp/server {:execution-options {:binary fake}})
        c (client/connect (client/in-process srv))
        schema {"type" "object" "required" ["checks_passed"]
                "properties" {"checks_passed" {"type" "boolean"}}
                "additionalProperties" false}
        options {"settings" {"sandbox" {"allowUnsandboxedCommands" false}
                             "env" {"MY_VAR" "1"}}}
        config #(get-in @(:engine p) [:sessions (get % "session") :config])
        wait-run #(first (get (call c "wait" {"runs" [(get % "run")] "timeout_ms" 10000}) "runs"))]
    (try
      (let [done (wait-run (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "hi"
                                              "output_schema" schema "native_options" options}))
            original (config done)
            again (wait-run (call c "follow_up" {"session" (get done "saved_session") "prompt" "more"}))]
        (is (= "succeeded" (get done "outcome")))
        (is (= "succeeded" (get again "outcome")))
        (is (= schema (:output-schema original)))
        (is (= (u/kebab-keys-one-level options) (:native-options original)))
        (is (= original (config again))))
      (finally (client/close c) ((:close! p))))))

(deftest default-working-directory
  (doseq [default-cwd [nil cwd]]
    (let [[srv p] (mcp/server {:default-cwd default-cwd :execution-options {:binary fake}})
          c (client/connect (client/in-process srv))]
      (try
        (let [spawned (call c "spawn" {"provider" "claude" "prompt" "hi"})]
          (if default-cwd
            (let [done (first (get (call c "wait" {"runs" [(get spawned "run")]}) "runs"))]
              (is (= "succeeded" (get done "outcome")))
              (is (= (.getCanonicalPath (io/file cwd)) (get-in done ["saved_session" "cwd"]))))
            (is (re-find #"cwd must be an absolute path" (:error spawned)))))
        (finally (client/close c) ((:close! p))))))
  (testing "explicit and profile directories take precedence over the default"
    (let [[srv p] (mcp/server {:default-cwd "/no/such/default"
                               :profiles {:quick {:provider :claude :cwd cwd}
                                          :sectioned {:providers [:claude] :claude {:cwd cwd}}}
                               :execution-options {:binary fake}})
          c (client/connect (client/in-process srv))]
      (try
        (doseq [args [{"provider" "claude" "cwd" cwd}
                     {"profile" "quick"} {"profile" "sectioned"}]]
          (let [spawned (call c "spawn" (assoc args "prompt" "hi"))
                done (first (get (call c "wait" {"runs" [(get spawned "run")]}) "runs"))]
            (is (= "succeeded" (get done "outcome")))
            (is (= (.getCanonicalPath (io/file cwd)) (get-in done ["saved_session" "cwd"])))))
        (finally (client/close c) ((:close! p)))))))

(deftest seven-tools-over-mcp
  (let [[srv p] (mcp/server {:execution-options {:binary fake}})
        c (client/connect (client/in-process srv))]
    (try
      (is (= #{"spawn" "follow_up" "inspect" "wait" "interrupt" "runs" "status"}
             (set (map #(get % "name") (client/list-tools c)))))
      (let [{:strs [run session]} (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "hi"
                                                  "native_options" {"permission_mode" "dontAsk"}})
            waited (call c "wait" {"runs" [run] "until" "all" "timeout_ms" 10000})]
        (is (true? (get waited "condition_met")))
        (is (= "echo: hi" (get-in waited ["runs" 0 "result" "text"])))
        (is (= "succeeded" (get (call c "inspect" {"run" run}) "outcome")))
        (let [saved (get-in waited ["runs" 0 "saved_session"])
              again (call c "follow_up" {"session" saved "prompt" "more"})]
          (is (string? (get again "run")))
          (is (not= session (get again "session"))))
        (let [slow (get (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "sleep 30"}) "run")]
          (is (= "cancelled" (get (call c "interrupt" {"run" slow}) "outcome"))))
        (let [limited (get (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "usage limit 4102444800"}) "run")]
          (call c "wait" {"runs" [limited] "timeout_ms" 10000})
          (is (= [{"provider" "claude" "state" "usage-limit" "until" "2100-01-01T00:00:00Z"}
                  {"provider" "codex" "state" "ok"}]
                 (mapv #(select-keys % ["provider" "state" "until"]) (get (call c "status" {}) "providers"))))
          (is (re-find #"claude is at its usage limit"
                       (:error (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "x"}))))))
      (is (re-find #"unknown or expired" (:error (call c "inspect" {"run" "run-404"}))))
      (is (re-find #"cwd" (:error (call c "spawn" {"provider" "codex" "cwd" "/nope/x" "prompt" "x"}))))
      (finally (client/close c) ((:close! p))))))

(deftest part-options
  (let [p (mcp/part {:profiles {:quick {:provider :claude :model "haiku"}}
                     :providers [:claude]
                     :roots [cwd]
                     :execution-options {:binary fake}})
        [srv] [(presa.server/server {:name "t" :version "1" :tools (:tools p) :resources (:resources p)})]
        c (client/connect (client/in-process srv))]
    (try
      (is (string? (:instructions p)))
      (is (re-find #"haiku" (get-in (client/read-resource c "clajent-mcp://profiles") [0 "text"])))
      (is (re-find #"one of claude" (:error (call c "spawn" {"provider" "codex" "cwd" cwd "prompt" "x"}))))
      (is (re-find #"outside the allowed roots" (:error (call c "spawn" {"profile" "quick" "cwd" "/tmp" "prompt" "x"}))))
      (let [{:strs [run]} (call c "spawn" {"profile" "quick" "cwd" cwd "prompt" "hi"})]
        (is (= "succeeded" (get-in (call c "wait" {"runs" [run]}) ["runs" 0 "outcome"]))))
      (finally (client/close c) ((:close! p))))))

(deftest profiles-in-spawns-schema
  (let [p (mcp/part {:profiles {:review {:provider :claude :model "haiku"}
                                :deep {:provider :codex :effort "high"}}
                     :execution-options {:binary fake}})
        profile (get-in (first (:tools p)) [:input-schema :properties :profile])]
    (is (= ["deep" "review"] (:enum profile)))
    (is (re-find #"deep \(codex, effort high\), review \(claude, haiku\)" (:description profile)))
    ((:close! p)))
  (testing "no profiles, no enum"
    (let [p (mcp/part {:execution-options {:binary fake}})]
      (is (nil? (get-in (first (:tools p)) [:input-schema :properties :profile :enum])))
      ((:close! p)))))

(deftest profiles-from-a-file
  (let [f (java.io.File/createTempFile "profiles" ".edn")]
    (spit f (pr-str {:quick {:provider :claude}}))
    (let [p (mcp/part {:profiles (.getPath f) :execution-options {:binary fake}})]
      (is (= 7 (count (:tools p))))
      ((:close! p)))
    (.delete f)))

(deftest layered-profiles
  (let [user (java.io.File/createTempFile "user" ".edn")
        project (java.io.File/createTempFile "project" ".edn")]
    (spit user (pr-str {:review {:provider :claude :model "haiku" :native-options {:tools [] :max-turns 2}}
                        :quick {:provider :claude}}))
    (spit project (pr-str {:review {:model "sonnet" :native-options {:max-turns 4}}}))
    (let [p (mcp/part {:profiles [(.getPath user) (.getPath project)] :execution-options {:binary fake}})
          merged (read-string ((:handler (first (:resources p))) nil))]
      (is (= {:provider :claude :model "sonnet" :native-options {:tools [] :max-turns 4}}
             (:review merged))
          "a project profile is merged over the user's, nested maps included")
      (is (= {:provider :claude} (:quick merged)))
      ((:close! p)))
    (.delete user) (.delete project)))

(def review-pr
  {:profile :quick
   :args {:repo {:desc "owner/name" :require true} :pr {:desc "number" :require true}}
   :prompt "review {{repo}}#{{pr}}"})

(deftest recipes
  (let [agent (mcp/part {:profiles {:quick {:provider :claude}} :execution-options {:binary fake}})
        p (mcp/recipe-part agent {'review-pr review-pr} cwd)
        c (client/connect (client/in-process (presa.server/server {:name "t" :version "1"
                                                                   :tools (into (:tools agent) (:tools p))})))]
    (try
      (is (some #(= "review_pr" (get % "name")) (client/list-tools c)))
      (testing "the instructions list the recipes by tool name"
        (is (re-find #"review_pr" (:instructions p)))
        (is (nil? (:instructions (mcp/recipe-part agent {} cwd)))))
      (testing "a call renders the prompt, appends to it, and waits when asked"
        (let [done (call c "review_pr" {"repo" "o/r" "pr" "7" "prompt" "focus on tests" "wait" true})]
          (is (= "succeeded" (get done "outcome")))
          (is (= "echo: review o/r#7\n\nfocus on tests" (get-in done ["result" "text"])))
          (is (= {"name" "review-pr"} (get done "recipe")) "the recipe's own name, not its tool name; no targets")
          (testing "session continues it with a follow-up"
            (let [again (call c "review_pr" {"repo" "o/r" "pr" "7" "session" (get done "session") "wait" true})]
              (is (= (get done "session") (get again "session")))
              (is (re-find #"resumed" (get-in again ["result" "text"])))
              (is (= {"name" "review-pr"} (get again "recipe")))))))
      (testing "without wait it returns at admission"
        (let [snap (call c "review_pr" {"repo" "o/r" "pr" "8"})]
          (is (string? (get snap "run")))
          (is (= "succeeded" (get-in (call c "wait" {"runs" [(get snap "run")]}) ["runs" 0 "outcome"])))))
      (testing "affinity keeps related calls in one conversation"
        (let [a (call c "review_pr" {"repo" "o/r" "pr" "9" "affinity" "o/r" "prompt" "context 100" "wait" true})
              b (call c "review_pr" {"repo" "o/r" "pr" "9" "affinity" "o/r" "prompt" "context 100" "wait" true})]
          (is (= ["started" "followed"] [(get-in a ["affinity" "action"]) (get-in b ["affinity" "action"])]))
          (is (= (get a "session") (get b "session")))
          (is (= {"tokens" 100} (get-in b ["result" "context_size"])))))
      (testing "spawn takes affinity"
        (let [a (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "context 100" "affinity" "x"})]
          (call c "wait" {"runs" [(get a "run")]})
          (is (= "followed" (get-in (call c "spawn" {"provider" "claude" "cwd" cwd "prompt" "y" "affinity" "x"})
                                    ["affinity" "action"])))))
      (testing "required and unknown arguments"
        (is (:error (call c "review_pr" {"repo" "o/r"})))
        (is (re-find #"unknown arguments: colour" (:error (call c "review_pr" {"repo" "o/r" "pr" "1" "colour" "red"})))))
      (finally (client/close c) ((:close! agent))))))

(deftest a-session-keeps-its-own-provider
  (is (= [:follow-up "s1" {:prompt "review o/r#7"}]
         (clajent.mcp.recipe/resolve-call review-pr {:repo "o/r" :pr "7" :session "s1"} "/p")))
  (is (thrown-with-msg? Exception #"provider, model cannot change it"
                        (clajent.mcp.recipe/resolve-call review-pr {:repo "o/r" :pr "7" :session "s1" :provider "codex" :model "x"} "/p")))
  (is (thrown-with-msg? Exception #"affinity cannot change it"
                        (clajent.mcp.recipe/resolve-call review-pr {:repo "o/r" :pr "7" :session "s1" :affinity "a"} "/p")))
  (is (= "a" (:affinity (second (clajent.mcp.recipe/resolve-call review-pr {:repo "o/r" :pr "7" :affinity "a"} "/p"))))))

(deftest layered-profiles-are-validated-together
  (is (thrown-with-msg? Exception #"profile r has both :provider and :providers"
                        (mcp/part {:profiles [{:r {:provider :claude :model "haiku"}}
                                              {:r {:providers [:claude :codex] :claude {:model "sonnet"} :codex {}}}]})))
  (is (thrown-with-msg? Exception #"profile r has provider sections, so its provider-specific fields \(:model\)"
                        (mcp/part {:profiles [{:r {:model "haiku"}}
                                              {:r {:providers [:claude :codex] :claude {:model "sonnet"} :codex {}}}]})))
  (let [p (mcp/part {:profiles [{:r {:providers [:claude :codex] :claude {:model "haiku"} :codex {:effort "low"}}}
                                {:r {:claude {:model "sonnet"}}}]
                     :execution-options {:binary fake}})
        profile (get-in (first (:tools p)) [:input-schema :properties :profile])]
    (is (re-find #"r \(claude or codex, balanced\)" (:description profile)))
    ((:close! p))))

(deftest recipe-command-lines
  (let [parse #(clajent.mcp.recipe/parse-args review-pr %)
        error #(try (parse %) nil (catch clojure.lang.ExceptionInfo e (ex-message e)))]
    (testing "--name value and --name=value, every value a string"
      (is (= {:repo "o/r" :pr "007" :prompt "x y" :model "true"}
             (parse ["--repo" "o/r" "--pr=007" "--prompt" "x y" "--model" "true"]))))
    (testing "errors"
      (is (re-find #"Required option: --pr" (error ["--repo" "o/r"])))
      (is (re-find #"Unknown option: --colour" (error ["--repo" "o/r" "--pr" "1" "--colour" "red"])))
      (is (re-find #"Missing value for option --repo" (error ["--pr" "1" "--repo"])))
      (is (re-find #"unexpected arguments: extra" (error ["--repo" "o/r" "--pr" "1" "extra"])))
      (is (:clajent.mcp/invalid (try (parse ["--repo" "o/r"]) (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
  (testing "help"
    (is (clajent.mcp.recipe/help? ["--repo" "o/r" "--help"]))
    (is (clajent.mcp.recipe/help? ["-h"]))
    (is (not (clajent.mcp.recipe/help? ["--repo" "o/r"])))
    (is (not (clajent.mcp.recipe/help? ["--prompt" "-h"])) "a value that reads -h is a value")
    (is (clajent.mcp.recipe/help? ["--prompt=x" "--help"]))
    (let [u (clajent.mcp.recipe/usage "review-pr" (assoc review-pr :doc "Review a pull request"))]
      (is (str/starts-with? u "Review a pull request\n\nusage: review-pr --repo <value> --pr <value> [options]"))
      (is (re-find #"--repo <value>\s+owner/name \(required\)" u))
      (is (re-find #"--session <value>" u) "the overrides are listed")))
  (is (= [:spawn {:prompt "review o/r#7" :cwd "/p" :profile "quick" :model "opus"}]
         (clajent.mcp.recipe/resolve-call review-pr {:repo "o/r" :pr "7" :model "opus"} "/p"))))

(deftest profile-files-are-re-read
  (let [f (java.io.File/createTempFile "profiles" ".edn")
        write! (fn [text] (spit f text) (.setLastModified f (+ (.lastModified f) 2000)))
        _ (spit f (pr-str {:p {:provider :claude :model "haiku" :cwd cwd}}))
        agent (mcp/part {:profiles (.getPath f) :execution-options {:binary fake}})
        recipes (mcp/recipe-part agent {'r {:profile :p :prompt "recipe"}} cwd)
        c (client/connect (client/in-process (presa.server/server {:name "t" :version "1"
                                                                   :tools (into (:tools agent) (:tools recipes))
                                                                   :resources (:resources agent)})))
        model (fn [snap] (get-in snap ["saved_session" "config" "model"]))
        spawned (fn [] (let [{:strs [run]} (call c "spawn" {"profile" "p" "prompt" "hi"})]
                         (first (get (call c "wait" {"runs" [run]}) "runs"))))]
    (try
      (is (= "haiku" (model (spawned))))
      (testing "an edit applies to the next spawn and recipe call"
        (write! (pr-str {:p {:provider :claude :model "sonnet" :cwd cwd}}))
        (is (= "sonnet" (model (spawned))))
        (write! (pr-str {:p {:provider :claude :model "opus" :cwd cwd}}))
        (is (= "opus" (model (call c "r" {"wait" true}))))
        (is (re-find #"opus" (get-in (client/read-resource c "clajent-mcp://profiles") [0 "text"]))))
      (testing "a broken file is an error until it is fixed"
        (write! "{:p {:provider")
        (is (re-find #"could not be re-read" (:error (call c "spawn" {"profile" "p" "prompt" "hi"}))))
        (write! (pr-str {:p {:provider :claude :model "haiku" :cwd cwd}}))
        (is (= "haiku" (model (spawned)))))
      (finally (client/close c) ((:close! agent)) (.delete f)))))

(deftest a-removed-profile-layer-drops-out
  (let [user (java.io.File/createTempFile "user" ".edn")
        project (java.io.File/createTempFile "project" ".edn")]
    (try
      (spit user (pr-str {:review {:provider :claude :model "haiku"}}))
      (spit project (pr-str {:review {:model "sonnet"} :quick {:provider :codex}}))
      (let [p (mcp/part {:profiles [(.getPath user) (.getPath project)]})]
        (try
          (is (= "sonnet" (get-in @(:engine p) [:profiles :review :model])))
          (is (.delete project))
          ((:refresh-profiles! p))
          (is (= {:review {:provider :claude :model "haiku"}} (:profiles @(:engine p))))
          (finally ((:close! p)))))
      (finally (.delete user) (.delete project)))))

(deftest a-missing-profile-file-is-read-when-it-appears
  (doseq [layered? [false true]]
    (let [f (java.io.File/createTempFile "profiles" ".edn")]
      (try
        (is (.delete f))
        (let [p (mcp/part {:profiles (if layered? [(.getPath f)] (.getPath f))})]
          (try
            (is (= {} (:profiles @(:engine p))))
            (spit f (pr-str {:quick {:provider :claude}}))
            (is (.setLastModified f 0) "existence changes even with the same modification time")
            ((:refresh-profiles! p))
            (is (= {:quick {:provider :claude}} (:profiles @(:engine p))))
            (finally ((:close! p)))))
        (finally (.delete f))))))

(deftest a-spawn-succeeds-after-a-layer-is-removed
  (let [user (java.io.File/createTempFile "user" ".edn")
        project (java.io.File/createTempFile "project" ".edn")]
    (try
      (spit user (pr-str {:p {:provider :claude :model "haiku" :cwd cwd}}))
      (spit project (pr-str {:p {:model "sonnet"}}))
      (let [p (mcp/part {:profiles [(.getPath user) (.getPath project)] :execution-options {:binary fake}})
            c (client/connect (client/in-process (presa.server/server {:name "t" :version "1"
                                                                       :tools (:tools p)})))]
        (try
          (is (.delete project))
          (let [{:strs [run]} (call c "spawn" {"profile" "p" "prompt" "hi"})
                snap (first (get (call c "wait" {"runs" [run]}) "runs"))]
            (is (= "succeeded" (get snap "outcome")))
            (is (= "haiku" (get-in snap ["saved_session" "config" "model"]))))
          (finally (client/close c) ((:close! p)))))
      (finally (.delete user) (.delete project)))))

(deftest a-second-refresh-does-not-re-read
  (let [f (java.io.File/createTempFile "profiles" ".edn")]
    (try
      (spit f (pr-str {:q {:provider :claude}}))
      (let [p (mcp/part {:profiles (.getPath f)})]
        (try
          (spit f (pr-str {:q {:provider :claude :model "opus"}}))
          (.setLastModified f (+ (.lastModified f) 2000))
          ((:refresh-profiles! p))
          (let [after (:profiles @(:engine p))]
            (is (= "opus" (get-in after [:q :model])))
            ((:refresh-profiles! p))
            (is (identical? after (:profiles @(:engine p)))))
          (finally ((:close! p)))))
      (finally (.delete f)))))

(deftest a-same-mtime-different-length-replacement-is-picked-up
  (let [f (java.io.File/createTempFile "profiles" ".edn")]
    (try
      (spit f (pr-str {:q {:provider :claude}}))
      (.setLastModified f 1000000)
      (let [p (mcp/part {:profiles (.getPath f)})]
        (try
          (spit f (pr-str {:q {:provider :claude :model "opus"}}))
          (is (.setLastModified f 1000000))
          ((:refresh-profiles! p))
          (is (= "opus" (get-in @(:engine p) [:profiles :q :model])))
          (finally ((:close! p)))))
      (finally (.delete f)))))

(deftest a-directory-as-a-profile-path-is-not-a-file
  (let [d (.toFile (java.nio.file.Files/createTempDirectory "profiles" (make-array java.nio.file.attribute.FileAttribute 0)))
        f (java.io.File/createTempFile "profiles" ".edn")]
    (try
      (is (thrown-with-msg? Exception #"not a file" (mcp/part {:profiles (.getPath d)})))
      (is (thrown-with-msg? Exception #"not a file" (mcp/part {:profiles [(.getPath d)]})))
      (testing "on reload, the engine keeps its profiles"
        (is (.delete f))
        (let [p (mcp/part {:profiles (.getPath f)})]
          (try
            (is (.mkdir f))
            (is (thrown-with-msg? Exception #"could not be re-read: .*not a file" ((:refresh-profiles! p))))
            (is (= {} (:profiles @(:engine p))))
            (finally ((:close! p))))))
      (finally (.delete f) (.delete d)))))

(deftest a-missing-explicit-profile-path-warns-on-stderr
  (let [f (java.io.File/createTempFile "profiles" ".edn")
        _ (is (.delete f))
        warn (fn [profiles]
               (let [err (java.io.StringWriter.)]
                 (binding [*err* err] ((:close! (mcp/part {:profiles profiles}))))
                 (str err)))]
    (doseq [profiles [(.getPath f) [(.getPath f)]]]
      (let [out (warn profiles)]
        (is (re-find (re-pattern (java.util.regex.Pattern/quote (.getPath f))) out))
        (is (= 1 (count (str/split-lines out))))))
    (is (= "" (warn {:q {:provider :claude}})))))

(deftest a-profile-map-is-not-re-read
  (let [p (mcp/part {:profiles {:q {:provider :claude}} :execution-options {:binary fake}})]
    (is (nil? ((:refresh-profiles! p))))
    ((:close! p))))

;; Optional sections and targets

(deftest optional-sections
  (let [render clajent.mcp.recipe/render]
    (is (= "Answer q. Start from src/." (render "Answer {{q}}.{{#paths}} Start from {{paths}}.{{/paths}}" {:q "q" :paths "src/"})))
    (is (= "Answer q." (render "Answer {{q}}.{{#paths}} Start from {{paths}}.{{/paths}}" {:q "q"})))
    (is (= "Answer q." (render "Answer {{q}}.{{#paths}} Start from {{paths}}.{{/paths}}" {:q "q" :paths " "})) "blank is not given")
    (is (= "everything" (render "{{^paths}}everything{{/paths}}{{#paths}}{{paths}}{{/paths}}" {})))
    (is (= "a\nb" (render "{{#x}}a\nb{{/x}}" {:x "1"})) "a section may span lines")
    (is (= "1 2" (render "{{#a}}{{a}}{{/a}} {{#b}}{{b}}{{/b}}" {:a "1" :b "2"})))
    (is (thrown-with-msg? Exception #"missing argument q" (render "{{q}}" {})))
    (testing "a section tag without its pair is an error"
      (is (thrown-with-msg? Exception #"unmatched section tag \{\{#paths\}\}" (render "a{{#paths}} b" {:paths "x"})))
      (is (thrown-with-msg? Exception #"unmatched section tag \{\{/paths\}\}" (render "a{{/paths}}" {})))
      (is (thrown-with-msg? Exception #"unmatched section tag \{\{#a\}\}" (render "{{#a}}x{{/b}}" {:a "1"}))))))

(def review
  {:profile :review
   :args {:pr {:desc "pull request"} :repo {:desc "owner/name"} :commit {:desc "commit"} :path {:desc "path"}}
   :targets {:pr {:prompt "Review PR {{pr}}{{#repo}} in {{repo}}{{/repo}}." :profile :review-pr :with [:repo]}
             :commit {:prompt "Review commit {{commit}}."}
             :path {:prompt "Review {{path}}."}
             :default {:prompt "Review the branch." :doc "the branch and uncommitted changes"}}
   :prompt "List bugs."})

(deftest targets
  (let [call #(clajent.mcp.recipe/resolve-call review % "/p")]
    (testing "the chosen target's prompt comes first, and its profile wins"
      (is (= [:spawn {:prompt "Review PR 7 in o/r.\n\nList bugs." :cwd "/p" :profile "review-pr"}]
             (call {:pr "7" :repo "o/r"})))
      (is (= [:spawn {:prompt "Review commit abc.\n\nList bugs." :cwd "/p" :profile "review"}]
             (call {:commit "abc"}))))
    (testing "none chosen uses the default, and the caller's prompt comes last"
      (is (= [:spawn {:prompt "Review the branch.\n\nList bugs.\n\nfocus on tests" :cwd "/p" :profile "review"}]
             (call {:prompt "focus on tests"}))))
    (testing "at most one target"
      (is (thrown-with-msg? Exception #"give at most one of commit, path, pr; got commit, pr"
                            (call {:pr "7" :commit "abc"}))))
    (testing "an argument that goes with another target"
      (is (thrown-with-msg? Exception #"repo goes with pr" (call {:commit "abc" :repo "o/r"})))
      (is (thrown-with-msg? Exception #"repo goes with pr" (call {:repo "o/r"}))))
    (testing "a blank target argument is not a choice"
      (is (= "review" (:profile (second (call {:pr ""}))))))
    (testing "a target must be one of the recipe's arguments"
      (is (thrown-with-msg? Exception #"targets must be arguments of the recipe: sha"
                            (clajent.mcp.recipe/resolve-call (assoc-in review [:targets :sha] {:prompt "x"}) {} "/p"))))
    (testing "without a default, no target means no target prompt"
      (is (= "List bugs." (:prompt (second (clajent.mcp.recipe/resolve-call (update review :targets dissoc :default) {} "/p")))))))
  (testing "the tool description and usage list the targets"
    (let [tool (first (clajent.mcp.recipe/tools nil {'review review} "/p" {:guarded identity}))]
      (is (re-find #"Give at most one of commit, path, pr; with none, the branch and uncommitted changes\."
                   (:description tool))))
    (is (re-find #"Give at most one of commit, path, pr"
                 (clajent.mcp.recipe/usage "review" review))))
  (testing "usage lists the recipe's arguments in order, then the shared ones"
    (let [u (clajent.mcp.recipe/usage "review" review)
          at #(str/index-of u (str "--" % " "))]
      (is (< (at "pr") (at "repo") (at "commit") (at "path") (at "provider") (at "model") (at "effort")
             (at "prompt") (at "cwd") (at "session") (at "affinity"))))))

(deftest recipes-take-a-typed-detached-override
  (let [recipe clajent.mcp.recipe/resolve-call]
    (testing "--detached is a flag with no value; --detached=false is accepted"
      (is (= {:repo "o/r" :pr "7" :detached true}
             (clajent.mcp.recipe/parse-args review-pr ["--repo" "o/r" "--pr" "7" "--detached"])))
      (is (= {:repo "o/r" :pr "7" :detached true}
             (clajent.mcp.recipe/parse-args review-pr ["--detached" "--repo" "o/r" "--pr" "7"])))
      (is (false? (:detached (clajent.mcp.recipe/parse-args review-pr ["--repo" "o/r" "--pr" "7" "--detached=false"])))))
    (testing "it reaches the spawn and the follow-up, and is absent unless given"
      (is (true? (:detached (second (recipe review-pr {:repo "o/r" :pr "7" :detached true} "/p")))))
      (is (not (contains? (second (recipe review-pr {:repo "o/r" :pr "7"} "/p")) :detached)))
      (is (= [:follow-up "s1" {:prompt "review o/r#7" :detached true}]
             (recipe review-pr {:repo "o/r" :pr "7" :session "s1" :detached true} "/p"))))
    (testing "the tool's argument is a boolean and the usage lists it"
      (let [tool (first (clajent.mcp.recipe/tools nil {'review review-pr} "/p" {:guarded identity}))]
        (is (= :boolean (get-in tool [:input-schema :properties :detached :type])))
        (is (= :string (get-in tool [:input-schema :properties :model :type])))
        (is (re-find #"detached" (:description tool))))
      (is (re-find #"--detached" (clajent.mcp.recipe/usage "review-pr" review-pr)))))
  (testing "a detached command-line run prints the run reference and does not wait"
    (with-redefs [clajent.mcp.engine/spawn (fn [_ a] (is (true? (:detached a)))
                                             {:run "run-9" :session "s9" :state "starting" :detached true})
                  clajent.mcp.engine/wait (fn [& _] (throw (ex-info "must not wait" {})))]
      (let [err (java.io.StringWriter.)
            out (binding [*err* err]
                  (with-out-str (is (= "run-9" (:run (clajent.mcp.recipe/run! nil review-pr ["--repo" "o/r" "--pr" "7" "--detached"]
                                                                              {:project cwd}))))))]
        (is (= "run-9\n" out))
        (is (re-find #"detached run-9" (str err))))))
  (testing "a detached run a fast worker already finished successfully is not a failed launch"
    ;; a failed launch calls System/exit 1, which would end this run, so reaching the
    ;; assertions at all means it exited 0 (returned)
    (with-redefs [clajent.mcp.engine/spawn (fn [_ _] {:run "run-8" :session "s8" :state "finished" :outcome "succeeded"
                                                      :detached true :result {:text "done"}})
                  clajent.mcp.engine/wait (fn [& _] (throw (ex-info "must not wait" {})))]
      (binding [*err* (java.io.StringWriter.)]
        (let [out (with-out-str (is (= "run-8" (:run (clajent.mcp.recipe/run! nil review-pr ["--repo" "o/r" "--pr" "7" "--detached"]
                                                                              {:project cwd})))))]
          (is (= "run-8\n" out))))))
  (testing "nor is one a fast worker already finished with another outcome"
    (doseq [[outcome error] [["failed" {:kind :provider :message "boom"}]
                             ["timed-out" {:kind :timeout}]
                             ["cancelled" {:kind :cancelled}]]]
      (with-redefs [clajent.mcp.engine/spawn (fn [_ _] {:run "run-7" :session "s7" :state "finished" :outcome outcome
                                                        :detached true :result {:error error}})
                    clajent.mcp.engine/wait (fn [& _] (throw (ex-info "must not wait" {})))]
        (binding [*err* (java.io.StringWriter.)]
          (let [out (with-out-str (is (= "run-7" (:run (clajent.mcp.recipe/run! nil review-pr ["--repo" "o/r" "--pr" "7" "--detached"]
                                                                                {:project cwd})))
                                      outcome))]
            (is (= "run-7\n" out) outcome)))))))

(deftest spawn-and-follow-up-take-detached
  (let [p (mcp/part {:execution-options {:binary fake}})
        props #(get-in (first (filter (fn [t] (= % (:name t))) (:tools p))) [:input-schema :properties :detached])]
    (is (= :boolean (:type (props "spawn"))))
    (is (= :boolean (:type (props "follow_up"))))
    (is (re-find #"lost" (:description (props "spawn"))))
    ((:close! p))))

(deftest a-command-line-run-records-the-name-it-was-given
  (let [g ((requiring-resolve 'clajent.mcp.engine/engine)
           {:profiles {:quick {:provider :claude}} :execution-options {:binary fake}})
        run #(let [snap (atom nil)]
               (binding [*err* (java.io.StringWriter.)]
                 (with-out-str
                   (reset! snap (apply clajent.mcp.recipe/run! g review-pr ["--repo" "o/r" "--pr" "7"] %&))))
               @snap)]
    (is (= {:name "review-pr"} (:recipe (run {:name "review-pr" :project cwd}))))
    (is (not (contains? (run {:project cwd}) :recipe)) "no name given: no placeholder recorded")))

(deftest config-overrides-add-across-layers
  (let [merged (fn [& layers] (#'mcp/profile-map (vec layers)))
        overrides #(get-in % [:p :native-options :config-overrides])]
    (testing "a later :config-overrides vector is appended, in order"
      (is (= ["a=1" "b=2" "c=3"]
             (overrides (merged {:p {:provider :codex :native-options {:config-overrides ["a=1" "b=2"]}}}
                                {:p {:native-options {:config-overrides ["c=3"]}}})))))
    (testing "in a provider section too, over three layers"
      (is (= ["a=1" "b=2" "c=3"]
             (get-in (merged {:p {:providers [:claude :codex] :claude {} :codex {:native-options {:config-overrides ["a=1"]}}}}
                             {:p {:codex {:native-options {:config-overrides ["b=2"]}}}}
                             {:p {:codex {:native-options {:config-overrides ["c=3"]}}}})
                     [:p :codex :native-options :config-overrides]))))
    (testing "other vectors still replace"
      (is (= ["Read(./**)"]
             (get-in (merged {:p {:provider :claude :native-options {:allowed-tools ["Bash" "Edit"]}}}
                             {:p {:native-options {:allowed-tools ["Read(./**)"]}}})
                     [:p :native-options :allowed-tools]))))
    (testing "a later override replaces an earlier one for the same or an overlapping key"
      (let [planned (fn [& layers]
                      (let [opts (:native-options (:p (apply merged layers)))]
                        (is (map? (core/plan {:provider :codex :cwd cwd :prompt "p" :provider-options opts})))
                        (:config-overrides opts)))
            layer (fn [& entries] {:p {:provider :codex :native-options {:config-overrides (vec entries)}}})]
        (is (= ["foo=2"] (planned (layer "foo=1") (layer "foo=2"))))
        (is (= ["a.b.c=2"] (planned (layer "a.b=1") (layer "a.b.c=2"))))
        (is (= ["a.b=1"] (planned (layer "a.b.c=2") (layer "a.b=1"))))
        (is (= ["x=1" "z=3" "foo = 2" "y=4"]
               (planned (layer "x=1" "foo=1" "z=3") (layer "foo = 2" "y=4"))))))
    (testing "a :config-overrides elsewhere than :native-options is replaced, not appended"
      (is (= {"default" {:config-overrides ["c=3"]}}
             (get-in (merged {:p {:provider :claude :output-schema {"default" {:config-overrides ["a=1"]}}}}
                             {:p {:output-schema {"default" {:config-overrides ["c=3"]}}}})
                     [:p :output-schema])))
      (is (= {"default" {"config-overrides" ["c=3"] :config-overrides ["c=3"]}}
             (get-in (merged {:p {:provider :claude :output-schema {"default" {"config-overrides" ["a=1"] :config-overrides ["a=1"]}}}}
                             {:p {:output-schema {"default" {"config-overrides" ["c=3"] :config-overrides ["c=3"]}}}})
                     [:p :output-schema]))))))

(deftest runs-tool-defaults-and-limits
  (let [other (.getCanonicalPath (.toFile (java.nio.file.Files/createTempDirectory "runs" (make-array java.nio.file.attribute.FileAttribute 0))))]
    (testing "a server with a project lists its runs, all_projects lists every one"
      (let [[srv p] (mcp/server {:default-cwd cwd :execution-options {:binary fake}})
            c (client/connect (client/in-process srv))]
        (try
          (let [mine (get (call c "spawn" {"provider" "claude" "prompt" "hi"}) "run")
                theirs (get (call c "spawn" {"provider" "claude" "cwd" other "prompt" "hi"}) "run")]
            (call c "wait" {"runs" [mine theirs] "timeout_ms" 10000})
            (is (= [mine] (mapv #(get % "run") (get (call c "runs" {}) "runs"))))
            (is (= [theirs mine] (mapv #(get % "run") (get (call c "runs" {"all_projects" true}) "runs"))))
            (is (= [theirs] (mapv #(get % "run") (get (call c "runs" {"project" other}) "runs"))))
            (is (= [theirs] (mapv #(get % "run") (get (call c "runs" {"cwd" other "all_projects" true}) "runs"))))
            (let [row (first (get (call c "runs" {"state" "finished"}) "runs"))]
              (is (= {"run" mine "state" "finished" "provider" "claude" "outcome" "succeeded"
                      "cwd" cwd "project_cwd" cwd}
                     (select-keys row ["run" "state" "provider" "outcome" "cwd" "project_cwd"])))
              (is (string? (get row "finished_at")))
              (is (not (contains? row "result"))))
            (is (empty? (get (call c "runs" {"state" "active"}) "runs")))
            (is (= 1 (count (get (call c "runs" {"all_projects" true "limit" 1}) "runs"))))
            (is (re-find #"limit must be" (:error (call c "runs" {"all_projects" true "limit" 501}))))
            (is (re-find #"allowed values" (:error (call c "runs" {"state" "paused"})))))
          (finally (client/close c) ((:close! p))))))
    (testing "a server without a project requires all_projects"
      (let [[srv p] (mcp/server {:execution-options {:binary fake}})
            c (client/connect (client/in-process srv))]
        (try
          (is (re-find #"all_projects" (:error (call c "runs" {}))))
          (is (= [] (get (call c "runs" {"all_projects" true}) "runs")))
          (finally (client/close c) ((:close! p))))))))

(deftest a-detached-command-line-run-that-failed-to-launch-exits-nonzero
  (let [form (pr-str
              `(do (require 'clajent.mcp.engine 'clajent.mcp.recipe)
                   (with-redefs [clajent.mcp.engine/spawn
                                 (fn [_# _#] {:run "run-9" :session "s9" :state "finished" :outcome "failed" :detached true
                                              :result {:error {:kind :launch-failed :message "could not launch"}}})]
                     (clajent.mcp.recipe/run! nil {:args {:task {:desc "what" :require true}} :prompt "{{task}}"}
                                              ["--task" "x" "--detached"] {:project ~cwd}))
                   (System/exit 0)))
        p (.start (doto (ProcessBuilder. ^java.util.List ["bb" "-cp" (.getCanonicalPath (io/file "src")) "-e" form])
                    (.directory (io/file cwd))))
        out (future (slurp (.getInputStream p)))
        err (future (slurp (.getErrorStream p)))]
    (if (.waitFor p 60 java.util.concurrent.TimeUnit/SECONDS)
      (do (is (= 1 (.exitValue p)))
          (is (re-find #"launch-failed" (str (deref out 10000 ""))) "the failure is printed")
          (is (re-find #"failed" (str (deref err 10000 "")))))
      (do (.destroyForcibly p) (is false "the process did not exit")))))
