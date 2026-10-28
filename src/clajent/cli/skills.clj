(ns clajent.cli.skills
  "Skill and recipe discovery for cj. Each layer root holds skills/ and recipes/.
  A skill is skills/NAME/SKILL.md (frontmatter name and description, then
  guidance). A recipe is recipes/NAME.clj whose first form is an ns with a
  docstring. Layers are searched in order; for each kind separately, a later
  layer replaces an earlier entry of the same name."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn source-root
  "The directory holding this library's skills/, recipes/ and plugin/: CJ_HOME when
  set, otherwise three levels above clajent/cli/skills.clj on the classpath."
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
  "Ordered [layer-keyword root] pairs for a working directory. Each root holds
  skills/ and recipes/."
  [cwd]
  [[:built-in (source-root)]
   [:user (config-dir)]
   [:project (io/file cwd ".cj")]])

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

(defn ns-form
  "The first form of a Clojure file when it is an ns form, else nil. Nothing is evaluated."
  [file]
  (try
    (with-open [r (java.io.PushbackReader. (io/reader file))]
      (let [form (binding [*read-eval* false] (read {:eof nil :read-cond :allow} r))]
        (when (and (seq? form) (= 'ns (first form)) (symbol? (second form))) form)))
    (catch Exception _ nil)))

(defn ns-doc
  "The docstring of an ns form, or nil."
  [form]
  (let [doc (nth form 2 nil)] (when (string? doc) doc)))

(defn ns-attrs
  "The attribute map of an ns form (after the optional docstring), or {}."
  [form]
  (let [more (drop (if (ns-doc form) 3 2) form)]
    (if (map? (first more)) (first more) {})))

(defn first-line [text]
  (some-> text str/split-lines first str/trim))

(defn dedent
  "Trim text and remove the indentation shared by its lines after the first, as
  in a docstring."
  [text]
  (let [[head & more] (str/split-lines (str/trim text))
        indent (->> more (remove str/blank?) (map #(count (re-find #"^ *" %))) (apply min Integer/MAX_VALUE))]
    (str/join "\n" (cons head (map #(if (str/blank? %) "" (subs % (min indent (count %)))) more)))))

(defn- read-skill [layer ^java.io.File dir]
  (let [doc (io/file dir "SKILL.md")]
    (when (.isFile doc)
      {:name (.getName dir)
       :description (:description (parse-frontmatter (slurp doc)))
       :layer layer
       :path (.getCanonicalPath dir)})))

(defn- read-recipe [layer ^java.io.File file]
  (let [n (.getName file)]
    (when (and (.isFile file) (str/ends-with? n ".clj"))
      {:name (subs n 0 (- (count n) 4))
       :description (first-line (some-> (ns-form file) ns-doc))
       :layer layer
       :path (.getCanonicalPath file)})))

(def ^:private kinds
  {:skills ["skills" read-skill]
   :recipes ["recipes" read-recipe]})

(defn all-entries
  "Every entry of kind (:skills or :recipes) under ordered [layer root] pairs, in
  layer order, including ones a later layer shadows."
  [kind layer-roots]
  (let [[sub read-entry] (kinds kind)]
    (vec (mapcat (fn [[layer root]]
                   (let [dir (some-> root (io/file sub))]
                     (when (and dir (.isDirectory ^java.io.File dir))
                       (->> (.listFiles ^java.io.File dir)
                            (sort-by #(.getName ^java.io.File %))
                            (keep #(read-entry layer %))))))
                 layer-roots))))

(defn- by-name [entries] (into {} (map (juxt :name identity)) entries))

(defn winners
  "The last entry per name (the highest layer), sorted by name."
  [entries]
  (->> entries by-name vals (sort-by :name) vec))

(defn with-shadowing
  "Entries of one kind, sorted by name then layer order, each marked :active? and,
  when shadowed, :shadowed-by with the winning layer."
  [entries]
  (let [indexed (map-indexed #(assoc %2 ::order %1) entries)
        winner (by-name indexed)]
    (->> indexed
         (map #(let [w (winner (:name %))]
                 (if (= (::order w) (::order %))
                   (assoc % :active? true)
                   (assoc % :active? false :shadowed-by (:layer w)))))
         (sort-by (juxt :name ::order))
         (mapv #(dissoc % ::order)))))

(defn discover
  "Active entries of kind (:skills or :recipes) visible from cwd. Project beats
  user beats built-in."
  [cwd kind] (winners (all-entries kind (layers cwd))))

(defn discover-all
  "Every entry of kind visible from cwd, shadowed ones included."
  [cwd kind] (with-shadowing (all-entries kind (layers cwd))))

(defn find-entry [entries entry-name]
  (some #(when (= entry-name (:name %)) %) entries))

(defn doc-text "A skill's SKILL.md text." [entry] (slurp (io/file (:path entry) "SKILL.md")))
