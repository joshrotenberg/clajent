(ns clajent.cli.skills
  "Skill and recipe discovery for cj. Each layer directory holds entry directories.
  An entry with SKILL.md (frontmatter name and description, then guidance) is a
  skill; one with main.clj (an ns with -main) is a recipe; it can be both. Layers
  are searched in order; a later layer replaces an earlier entry of the same name."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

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

(defn- ns-form
  "The first form of a Clojure file when it is an ns form, else nil. Nothing is evaluated."
  [file]
  (try
    (with-open [r (java.io.PushbackReader. (io/reader file))]
      (let [form (binding [*read-eval* false] (read {:eof nil :read-cond :allow} r))]
        (when (and (seq? form) (= 'ns (first form)) (symbol? (second form))) form)))
    (catch Exception _ nil)))

(defn- ns-doc [form]
  (let [doc (nth form 2 nil)] (when (string? doc) doc)))

(defn- first-line [text]
  (some-> text str/split-lines first str/trim))

(defn read-entry
  "Read one entry directory, or nil when it has neither SKILL.md nor main.clj."
  [layer ^java.io.File dir]
  (let [doc (io/file dir "SKILL.md") main (io/file dir "main.clj")
        skill? (.isFile doc) recipe? (.isFile main)]
    (when (or skill? recipe?)
      {:name (.getName dir)
       :description (or (when skill? (:description (parse-frontmatter (slurp doc))))
                        (when recipe? (first-line (some-> (ns-form main) ns-doc))))
       :layer layer
       :skill? skill?
       :recipe? recipe?
       :path (.getCanonicalPath dir)})))

(defn all-entries
  "Every entry in ordered [layer directory] pairs, in layer order, including
  ones a later layer shadows."
  [layer-dirs]
  (vec (mapcat (fn [[layer dir]]
                 (when (and dir (.isDirectory ^java.io.File dir))
                   (->> (.listFiles ^java.io.File dir)
                        (filter #(.isDirectory ^java.io.File %))
                        (sort-by #(.getName ^java.io.File %))
                        (keep #(read-entry layer %)))))
               layer-dirs)))

(defn discover-layers
  "Active entries from ordered [layer directory] pairs, sorted by name. A later
  layer replaces an earlier entry of the same name, so project beats user beats built-in."
  [layer-dirs]
  (->> (all-entries layer-dirs)
       (reduce #(assoc %1 (:name %2) %2) {})
       vals
       (sort-by :name)
       vec))

(defn with-shadowing
  "All entries sorted by name then layer, each marked :active? and, when shadowed,
  :shadowed-by with the winning layer."
  [entries]
  (let [winners (reduce #(assoc %1 (:name %2) %2) {} entries)
        order (into {} (map-indexed (fn [i e] [e i]) entries))]
    (->> entries
         (map #(let [w (winners (:name %))]
                 (if (identical? w %)
                   (assoc % :active? true)
                   (assoc % :active? false :shadowed-by (:layer w)))))
         (sort-by (juxt :name #(order (dissoc % :active? :shadowed-by))))
         vec)))

(defn discover
  "Return every active entry visible from cwd."
  [cwd] (discover-layers (layers cwd)))

(defn discover-all
  "Return every entry visible from cwd, shadowed ones included, with :active?."
  [cwd] (with-shadowing (all-entries (layers cwd))))

(defn skills "Entries with a SKILL.md." [entries] (filterv :skill? entries))
(defn recipes "Entries with a main.clj." [entries] (filterv :recipe? entries))

(defn find-entry [entries entry-name]
  (some #(when (= entry-name (:name %)) %) entries))

(defn doc-text [entry] (slurp (io/file (:path entry) "SKILL.md")))

(defn recipe-help
  "Help text for a recipe: its ns docstring, then its SKILL.md when it has one."
  [entry]
  (str/join "\n\n" (remove str/blank?
                            [(str "cj run " (:name entry))
                             (some-> (ns-form (io/file (:path entry) "main.clj")) ns-doc str/trim)
                             (when (:skill? entry) (doc-text entry))])))

(defn run-recipe
  "Load the recipe's main.clj and apply its ns's -main to args."
  [entry args]
  (let [file (io/file (:path entry) "main.clj")
        ns-sym (second (ns-form file))]
    (when-not ns-sym
      (throw (ex-info "main.clj must start with an ns form" {:kind :invalid-recipe :path (str file)})))
    (load-file (str file))
    (if-let [main (ns-resolve (the-ns ns-sym) '-main)]
      (apply main args)
      (throw (ex-info "main.clj defines no -main" {:kind :invalid-recipe :path (str file)})))))
