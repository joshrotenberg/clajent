(ns lab.context-snapshot
  "Append-only project context files. A reference proves construction, not provider delivery."
  (:require [clojure.java.io :as io]
            [lab.project-context :as context])
  (:import (java.io FileOutputStream)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute PosixFilePermissions)
           (java.security MessageDigest)
           (java.util HexFormat)))

(defn sha256 [bytes]
  (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") ^bytes bytes)))

(defn save!
  "Writes a fresh private file before publishing its reference. Never overwrites a prior file.
  If subsequent state persistence fails, an unreferenced file can remain for inspection."
  [artifact-dir cycle-id created-at ctx]
  (let [text (context/serialize ctx)
        bytes (.getBytes text StandardCharsets/UTF_8)
        dir (.toPath (io/file artifact-dir cycle-id))]
    (when (> (alength bytes) context/default-max-bytes)
      (throw (ex-info "Project context exceeds the snapshot byte limit." {})))
    (Files/createDirectories dir (into-array FileAttribute
                                  [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rwx------"))]))
    (let [path (Files/createTempFile dir "context-" ".edn"
                 (into-array FileAttribute
                   [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))]))]
      (try
        (with-open [out (FileOutputStream. (.toFile path))]
          (.write out bytes)
          (.sync (.getFD out)))
        (Files/setPosixFilePermissions path (PosixFilePermissions/fromString "r--------"))
        {:version 1 :scope :project-context :provenance :constructed
         :cycle-id cycle-id :created-at created-at :path (str (.toAbsolutePath path))
         :bytes (alength bytes) :sha256 (sha256 bytes)}
        (catch Exception error
          (Files/deleteIfExists path)
          (throw error))))))

(defn read-text
  "Recovers exact UTF-8 text only when its saved size and SHA-256 match.
  Local operator API; no file paths are accepted from browser commands."
  [{:keys [path bytes sha256] :as reference}]
  (when-not (and (= 1 (:version reference)) (= :project-context (:scope reference))
                 (= :constructed (:provenance reference))
                 (integer? bytes) (<= 0 bytes context/default-max-bytes))
    (throw (ex-info "Invalid or oversized project context reference." {:reason :invalid-reference})))
  (with-open [in (io/input-stream path)]
    (let [body (.readNBytes in (inc bytes))]
      (when-not (and (= bytes (alength body)) (= sha256 (lab.context-snapshot/sha256 body)))
        (throw (ex-info "Project context file does not match its saved reference." {:reason :mismatch})))
      (String. body StandardCharsets/UTF_8))))
