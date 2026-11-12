(ns clajent.mcp.install
  "Install a toolkit's files over an existing copy without losing edits to it: a
  three-way merge of the release, the last release installed, and the
  installed file. The last release is kept under .kit-install/ in the
  installed directory. (That directory name and its format date from when
  this was only for the kit, and stay as they are so existing installs keep
  working.) Files are text; files the toolkit does not ship are not looked
  at."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clajent.internal.worktree :as worktree])
  (:import (java.io File)
           (java.nio.file CopyOption Files StandardCopyOption)))

(def default-paths
  "What a toolkit ships, relative to its directory."
  ["bb.edn" "agents.edn" "skills"])

(def ^:private state-dir ".kit-install")

(def ^:private conflict-marker #"(?m)^<<<<<<< installed$")

(defn- tree
  "{path relative to dir: text} of the files at paths under dir."
  [dir paths]
  (let [prefix (inc (count (.getPath (io/file dir))))]
    (into (sorted-map)
          (for [p paths
                ^File f (file-seq (io/file dir p))
                :when (and (.isFile f) (not= ".DS_Store" (.getName f)))]
            [(subs (.getPath f) prefix) (slurp f)]))))

(defn- read-text [^File f]
  (when (.isFile f) (slurp f)))

(defn- write-text!
  "Replace f in one step, so a running program never reads half a file."
  [^File f text]
  (io/make-parents f)
  (let [tmp (io/file (str (.getPath f) ".install-tmp"))]
    (spit tmp text)
    (Files/move (.toPath ^File tmp) (.toPath f)
                (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING StandardCopyOption/ATOMIC_MOVE]))))

(defn- merge-three
  "git merge-file of the three texts: {:text :clean?}."
  [installed base release]
  (let [dir (.toFile (Files/createTempDirectory "install-merge" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (spit (io/file dir "installed") installed)
      (spit (io/file dir "base") base)
      (spit (io/file dir "release") release)
      (let [{:keys [exit out err]} (worktree/run-git dir "merge-file" "-p" "-L" "installed" "-L" "last release"
                                                     "-L" "release" "installed" "base" "release")]
        (when-not (<= 0 exit 127)
          (throw (ex-info (str "git merge-file failed: " (str/trim (str err))) {:exit exit})))
        {:text out :clean? (zero? exit)})
      (finally (run! io/delete-file (reverse (file-seq dir)))))))

(defn- problem
  "Why text cannot be left installed at path, or nil."
  [path text]
  (cond
    (re-find conflict-marker text) :conflict-markers
    (and (str/ends-with? path ".edn")
         (try (edn/read-string text) false (catch Exception _ true))) :invalid-edn))

(defn- past-release
  "installed, when it is a version of path in the git history of from."
  [from path installed]
  (let [{:keys [exit out]} (worktree/run-git from "log" "--format=%H" "--" path)]
    (when (and (zero? exit)
               (some (fn [sha] (let [shown (worktree/run-git from "show" (str sha ":./" path))]
                                 (and (zero? (:exit shown)) (= installed (:out shown)))))
                     (str/split-lines out)))
      installed)))

(defn- conflict [path reason text release]
  {:path path :action :conflict :reason reason :text text :release release})

(defn- checked
  "decision, or a conflict when text cannot be left installed at path."
  [{:keys [path text] :as decision} release]
  (if-let [reason (problem path text)]
    (conflict path reason text release)
    decision))

(defn- decide
  "What to do with path, given its release, last release and installed text."
  [from path release last-release installed]
  (let [base (or last-release
                 (when (and release installed (not= release installed))
                   (past-release from path installed)))
        unedited? (= installed base)]
    (cond
      (and (nil? release) (nil? installed)) {:path path :action :current}
      (nil? release) {:path path :action (if unedited? :delete :kept-dropped)}
      (and (nil? installed) (nil? base)) {:path path :action :add :text release}
      (nil? installed) {:path path :action :left-removed}
      (= installed release) {:path path :action :current}
      unedited? {:path path :action :replace :text release}
      (nil? base) (conflict path :no-base (:text (merge-three installed "" release)) release)
      (= base release) (checked {:path path :action :keep :text installed} release)
      :else (let [{:keys [text clean?]} (merge-three installed base release)]
              (if clean?
                (checked {:path path :action :merged :text text} release)
                (conflict path :overlap text release))))))

(defn- merge-file ^File [to path] (io/file to (str path ".merge")))

(defn- settle-resolved!
  "A conflict whose .merge file is gone has been resolved: the release it was
  against becomes that file's base."
  [to base-dir pending-dir]
  (doseq [[path text] (tree pending-dir (.list (io/file pending-dir)))
          :when (not (.exists (merge-file to path)))]
    (write-text! (io/file base-dir path) text)
    (io/delete-file (io/file pending-dir path))))

(defn- record-conflicts!
  "Write each conflict's .merge file, unless one is already there for the same
  release, where it may be half resolved."
  [to pending-dir conflicts]
  (doseq [{:keys [path text release]} conflicts
          :let [pending (io/file pending-dir path)]
          :when (not (and (.exists (merge-file to path)) (= release (read-text pending))))]
    (write-text! (merge-file to path) text)
    (write-text! pending release)))

(defn- apply-decisions!
  "Change the installed files, then record the release as the new base."
  [to base-dir pending-dir decisions release]
  (doseq [{:keys [path action text]} decisions]
    (case action
      (:add :replace :merged) (write-text! (io/file to path) text)
      :delete (io/delete-file (io/file to path))
      nil))
  (doseq [[path text] release] (write-text! (io/file base-dir path) text))
  (doseq [{:keys [path]} decisions
          :when (not (contains? release path))]
    (io/delete-file (io/file base-dir path) true))
  (doseq [[path _] (tree pending-dir (.list (io/file pending-dir)))]
    (io/delete-file (merge-file to path) true)
    (io/delete-file (io/file pending-dir path))))

(defn update!
  "Install :paths (default `default-paths`) from the release directory :from
  into :to, keeping edits made in :to. With a conflict, no installed file
  changes: `<file>.merge` is written beside each one. Move a fixed one over
  its file, or delete it to keep the file as it is, and run this again.

  A file with no recorded last release is compared with its versions in the
  git history of :from. Returns {:ok? :from :to :files [{:path :action}]}, a
  conflict with :reason and :merge, its .merge file; see `report`."
  [{:keys [from to paths] :or {paths default-paths}}]
  (when (= (.getCanonicalPath (io/file from)) (.getCanonicalPath (io/file to)))
    (throw (ex-info "cannot update an install from itself: run this from the release, such as a clajent checkout's kit/"
                    {:from from :to to})))
  (let [base-dir (io/file to state-dir "base")
        pending-dir (io/file to state-dir "pending")
        release (tree from paths)]
    (when (empty? release)
      (throw (ex-info (str "no toolkit files in " from) {:from from :paths paths})))
    (settle-resolved! to base-dir pending-dir)
    (let [last-release (tree base-dir paths)
          decisions (mapv (fn [path]
                            (decide from path (get release path) (get last-release path)
                                    (read-text (io/file to path))))
                          (distinct (concat (keys release) (keys last-release))))
          conflicts (filterv #(= :conflict (:action %)) decisions)]
      (if (seq conflicts)
        (record-conflicts! to pending-dir conflicts)
        (apply-decisions! to base-dir pending-dir decisions release))
      {:ok? (empty? conflicts) :from from :to to
       :files (mapv (fn [{:keys [path action reason]}]
                      (cond-> {:path path :action action}
                        reason (assoc :reason reason :merge (.getPath (merge-file to path)))))
                    decisions)})))

(def ^:private action-text
  {:add "added" :replace "updated" :merged "merged with your changes" :keep "kept your version"
   :delete "removed, as the release no longer has it"
   :kept-dropped "kept your edited copy, which the release no longer has"
   :left-removed "left removed, as you removed it"})

(def ^:private reason-text
  {:overlap "your changes and the release change the same lines"
   :no-base "edited, with no record of the release it came from"
   :invalid-edn "the merged file is not valid EDN"
   :conflict-markers "the file still has conflict markers"})

(defn report
  "update!'s result, as text."
  [{:keys [ok? to files]}]
  (let [changes (remove #(contains? #{:current :conflict} (:action %)) files)
        conflicts (filter #(= :conflict (:action %)) files)]
    (str/join
     "\n"
     (if ok?
       (cons (if (seq changes) (str "install updated in " to) (str "install in " to " is current"))
             (for [{:keys [path action]} changes]
               (str "  " path ": " (action-text action))))
       (concat
        [(str "install in " to " not updated, nothing was changed: " (count conflicts) " to resolve")]
        (for [{:keys [path reason merge]} conflicts]
          (str "  " path ": " (reason-text reason) "; see " merge))
        ["Fix each .merge file and move it over the file, or delete it to keep the file as it is, then run this again."])))))
