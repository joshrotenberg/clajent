(ns dogfood.prepare-context-checks
  "Write fresh issue6 check inputs. Loading is passive; no provider work."
  (:require [clojure.java.io :as io] [clojure.string :as str] [clajent.git :as git]))
(load-file "dogfood/workflows/integrate_pr.clj")
(defn -main [attempt output]
  (let [target (.getCanonicalPath (io/file ".")) id (str/replace attempt "/" "-")
        bb-id (str id "-bb") jvm-id (str id "-jvm")
        input {:issue 6 :id id :phase :verify
               :attempt-dir (str target "/dogfood/attempts/" attempt)
               :target target :library-root target :base (git/resolve-commit target "origin/main")
               :skill-path "dogfood/skills/clajent/context.edn"
               :previous-attempts ["006/007-verification" "006/008-context-reuse" "006/009-review"]
               :commands [{:key :bb-suite :argv ["bb" (str "-Dclajent.test.command-id=" bb-id) "test"]
                           :expect-runtime :bb :command-id bb-id}
                          {:key :jvm-suite :argv ["clojure" "-Srepro" (str "-J-Dclajent.test.command-id=" jvm-id) "-M:test"]
                           :expect-runtime :jvm :command-id jvm-id}
                          {:key :bb-example :argv ["bb" "-m" "clajent.context-example"]}
                          {:key :jvm-example :argv ["clojure" "-Srepro" "-M:repl" "-m" "clajent.context-example"]}]}]
    (assert (not (.exists (io/file output))))
    (dogfood.integrate-pr/save! output input)
    (prn {:prepared output :revision (git/resolve-commit target "HEAD")})))
