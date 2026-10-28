(ns clajent.cli.skills
  "Skill discovery for cj. A skill is a directory holding SKILL.md (frontmatter
  name and description, then guidance) and optionally main.clj (an ns with -main).
  Layers are searched in order; a later layer replaces an earlier skill of the same name."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(def reserved #{"init" "doctor" "skills" "eval" "help"})

(defn source-root
  "The directory holding this library's skills/ and plugin/: CJ_HOME when set,
  otherwise three levels above clajent/cli/skills.clj on the classpath."
  []
  (if-let [home (System/getenv "CJ_HOME")]
    (.getCanonicalFile (io/file home))
    (let [url (io/resource "clajent/cli/skills.clj")]
      (when (and url (= "file" (.getProtocol url)))
        (-> (io/file (.toURI url)) .getParentFile .getParentFile .getParentFile .getParentFile)))))

(defn config-dir
  "$XDG_CONFIG_HOME/cj, or ~/.config/cj."
  []
  (io/file (or (System/getenv "XDG_CONFIG_HOME")
               (str (System/getProperty "user.home") "/.config"))
           "cj"))

(defn layers
  "Ordered [layer-keyword directory] pairs for a working directory."
  [cwd]
  [[:built-in (some-> (source-root) (io/file "skills"))]
   [:user (io/file (config-dir) "skills")]
   [:project (io/file cwd ".cj" "skills")]])

(defn parse-frontmatter
  "Read the leading --- block of SKILL.md text as a map of keyword to string.
  Only flat `key: value` lines are read."
  [text]
  (let [lines (str/split-lines text)]
    (if (= "---" (str/trim (or (first lines) "")))
      (->> (rest lines)
           (take-while #(not= "---" (str/trim %)))
           (keep #(re-matches #"\s*([A-Za-z0-9_-]+)\s*:\s*(.*?)\s*" %))
           (into {} (map (fn [[_ k v]] [(keyword k) (str/replace v #"^\"|\"$" "")]))))
      {})))

(defn read-skill
  "Read one skill directory, or nil when it has no SKILL.md."
  [layer ^java.io.File dir]
  (let [doc (io/file dir "SKILL.md") main (io/file dir "main.clj")]
    (when (.isFile doc)
      (let [front (parse-frontmatter (slurp doc))]
        {:name (.getName dir)
         :description (:description front)
         :layer layer
         :runnable? (.isFile main)
         :path (.getCanonicalPath dir)}))))

(defn discover-layers
  "Return skills from ordered [layer directory] pairs, sorted by name, each layer
  overriding the last."
  [layer-dirs]
  (->> layer-dirs
       (mapcat (fn [[layer dir]]
                 (when (and dir (.isDirectory ^java.io.File dir))
                   (->> (.listFiles ^java.io.File dir)
                        (filter #(.isDirectory ^java.io.File %))
                        (keep #(read-skill layer %))))))
       (remove #(reserved (:name %)))
       (reduce #(assoc %1 (:name %2) %2) {})
       vals
       (sort-by :name)
       vec))

(defn discover
  "Return skills visible from cwd."
  [cwd] (discover-layers (layers cwd)))

(defn find-skill [cwd skill-name]
  (some #(when (= skill-name (:name %)) %) (discover cwd)))

(defn doc-text [skill] (slurp (io/file (:path skill) "SKILL.md")))

(defn- main-ns
  "The namespace symbol declared by the first form of main.clj."
  [file]
  (with-open [r (java.io.PushbackReader. (io/reader file))]
    (let [form (read r)]
      (when (and (seq? form) (= 'ns (first form)) (symbol? (second form)))
        (second form)))))

(defn run-skill
  "Load the skill's main.clj and apply its ns's -main to args."
  [skill args]
  (let [file (io/file (:path skill) "main.clj")
        ns-sym (main-ns file)]
    (when-not ns-sym
      (throw (ex-info "main.clj must start with an ns form" {:kind :invalid-skill :path (str file)})))
    (load-file (str file))
    (if-let [main (ns-resolve (the-ns ns-sym) '-main)]
      (apply main args)
      (throw (ex-info "main.clj defines no -main" {:kind :invalid-skill :path (str file)})))))
