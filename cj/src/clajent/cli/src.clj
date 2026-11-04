(ns clajent.cli.src
  "Library source roots for cj. The user root ($XDG_CONFIG_HOME/cj/src) holds
  user.* namespaces and the project root (.cj/src) holds project.* namespaces.
  cj run, eval, doc and nrepl add the roots that exist to the classpath; cj doctor
  checks them by reading ns forms without evaluating them."
  (:require [clajent.cli.skills :as skills]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def prefixes
  "The namespace prefix, and directory under the root, each layer may use."
  {:user "user" :project "project"})

(defn roots
  "Ordered [layer root] pairs of source roots for a working directory."
  [cwd]
  [[:user (io/file (skills/config-dir) "src")]
   [:project (io/file cwd ".cj" "src")]])

(defn- thread-loader
  "The topmost DynamicClassLoader among the calling thread's context class
  loader and its parents, the one nREPL (1.3 and later) gives its threads.
  When there is none, a new one becomes the thread's context class loader."
  []
  (let [thread (Thread/currentThread)
        loader (.getContextClassLoader thread)]
    (or (last (filter #(instance? clojure.lang.DynamicClassLoader %)
                      (take-while some? (iterate #(.getParent ^ClassLoader %) loader))))
        (let [d (clojure.lang.DynamicClassLoader. loader)]
          (.setContextClassLoader thread d)
          d))))

(defonce ^:private added (atom #{}))

(defn add-to-classpath!
  "Add each root directory that exists to the classpath. Returns the canonical
  paths of the roots present. Under Babashka the classpath belongs to the
  process and each root is added once. On the JVM a root goes on the calling
  thread's thread-loader unless that loader has it already, so roots made
  after an nREPL server started reach every session from any one of them."
  [layer-roots]
  (let [loader (when-not (System/getProperty "babashka.version") (thread-loader))]
    (vec (for [[_ ^java.io.File root] layer-roots
               :when (.isDirectory root)
               :let [path (.getCanonicalPath root)]]
           (do (if loader
                 (let [url (.toURL (.toURI (io/file path)))]
                   (when-not (some #{(str url)} (map str (.getURLs ^clojure.lang.DynamicClassLoader loader)))
                     (.addURL ^clojure.lang.DynamicClassLoader loader url)))
                 (when-not (@added path)
                   ((requiring-resolve 'babashka.classpath/add-classpath) path)
                   (swap! added conj path)))
               path)))))

(defn- lib-names
  "Library symbols named by the arguments of one :require or :use clause."
  [args]
  (mapcat (fn [spec]
            (cond
              (symbol? spec) [spec]
              (and (sequential? spec) (symbol? (first spec)))
              (let [[head & more] spec]
                (if (or (empty? more) (keyword? (first more)))
                  [head]
                  (for [lib (lib-names more)] (symbol (str head "." lib)))))
              :else []))
          args))

(defn ns-requires
  "Library symbols an ns form loads through :require and :use."
  [form]
  (set (mapcat #(when (and (seq? %) (#{:require :use} (first %))) (lib-names (rest %)))
               form)))

(defn- files
  "Regular files under dir, skipping hidden names and not following symlinked
  directories (so a link loop or a link to a large tree is not walked)."
  [^java.io.File dir]
  (when (.isDirectory dir)
    (->> (tree-seq #(and (.isDirectory ^java.io.File %)
                         (not (java.nio.file.Files/isSymbolicLink (.toPath ^java.io.File %))))
                   #(.listFiles ^java.io.File %)
                   dir)
         (filter #(and (.isFile ^java.io.File %) (not (str/starts-with? (.getName ^java.io.File %) ".")))))))

(defn- relative [^java.io.File root ^java.io.File f]
  (str (.relativize (.toPath (.getCanonicalFile root)) (.toPath (.getCanonicalFile f)))))

(defn- clojure-file? [^java.io.File f]
  (boolean (re-find #"\.(clj|cljc|bb)$" (.getName f))))

(defn warnings
  "Checks over source roots and the project recipes directory:
  :wrong-prefix for a file under a root outside its layer's directory, and
  :project-requires-user for a project recipe or source file whose ns form
  requires a user.* namespace."
  [layer-roots project-recipes]
  (let [root-of (into {} layer-roots)
        wrong (for [[layer root] layer-roots
                    f (sort (files root))
                    :let [rel (relative root f)]
                    :when (not (str/starts-with? rel (str (prefixes layer) java.io.File/separator)))]
                {:kind :wrong-prefix :layer layer :path (.getCanonicalPath ^java.io.File f)
                 :expected (str (prefixes layer) "/")})
        project-files (filter clojure-file? (concat (some-> project-recipes files sort)
                                                    (some-> (root-of :project) files sort)))
        user-requires (for [f project-files
                            :let [libs (some->> (skills/ns-form f) ns-requires
                                                (filter #(str/starts-with? (str %) "user."))
                                                sort vec)]
                            :when (seq libs)]
                        {:kind :project-requires-user :path (.getCanonicalPath ^java.io.File f) :requires libs})]
    (vec (concat wrong user-requires))))

(defn report
  "cj doctor's :src and :warnings for a working directory."
  [cwd]
  (let [layer-roots (roots cwd)]
    {:src (into (sorted-map)
                (for [[layer ^java.io.File root] layer-roots]
                  [layer {:path (str root) :exists? (.isDirectory root)}]))
     :warnings (warnings layer-roots (io/file cwd ".cj" "recipes"))}))
