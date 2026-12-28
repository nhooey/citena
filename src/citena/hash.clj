(ns citena.hash
  "Pure deterministic SHA-256 hashing, container-kind-aware whitespace
  normalization, and RFC 8785 JCS canonical JSON hashing."
  (:require
   [cheshire.core :as json]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [clojure.walk :as walk])
  (:import
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)
   (java.util HexFormat)
   (org.erdtman.jcs JsonCanonicalizer)))

(def prose-container-kinds
  "Container kinds where single soft line breaks and inline whitespace runs are
  folded during `container_norm_sha256` normalization."
  #{:heading_section :paragraph :list_item :blockquote :html_element})

(def line-sensitive-container-kinds
  "Container kinds where newlines and indentation are preserved during
  `container_norm_sha256` normalization."
  #{:fenced_code :table :json_pointer})

(def ^:private hex-format
  (HexFormat/of))

(defn format-sha256-digest
  "Formats a raw 32-byte SHA-256 digest byte array as
  `\"sha256:<64 lowercase hex>\"`."
  [^bytes digest-bytes]
  (str "sha256:" (.formatHex ^HexFormat hex-format digest-bytes)))

(defn sha256-bytes
  "Returns `\"sha256:<64 lowercase hex>\"` over raw byte array `bs`."
  [^bytes bs]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (.update digest bs)
    (format-sha256-digest (.digest digest))))

(defn sha256-string
  "Returns `\"sha256:<64 lowercase hex>\"` over UTF-8 bytes of `s`."
  [^String s]
  (sha256-bytes (.getBytes s StandardCharsets/UTF_8)))

(defn- normalize-line-endings-and-trailing-spaces
  [^String text]
  (->> (string/split (utf8/normalize-line-endings text) #"\n" -1)
       (map #(string/replace % #"[ \t]+$" ""))
       (string/join "\n")))

(defn- normalize-prose
  [^String text]
  (let [base (normalize-line-endings-and-trailing-spaces text)]
    (->> (string/split base #"\n{2,}" -1)
         (map (fn [para]
                (-> para
                    (string/replace "\n" " ")
                    (string/replace #"[ \t]+" " ")
                    (string/trim))))
         (remove empty?)
         (string/join "\n\n"))))

(defn normalize-whitespace
  "Applies container-kind-aware whitespace normalization for
  `container_norm_sha256`:

  - Prose (`:heading_section`, `:paragraph`, `:list_item`, `:blockquote`,
    `:html_element`):
    CRLF/CR -> LF, trims trailing per-line spaces, collapses `\n\n+` to `\n\n`,
    folds single `\n` to a single space, and collapses inline horizontal
    whitespace runs.
  - Line-sensitive (`:fenced_code`, `:table`): CRLF/CR -> LF and trims trailing
    per-line spaces while preserving all newlines and indentation."
  [container-kind ^String text]
  (cond
    (contains? prose-container-kinds container-kind)
    (normalize-prose (or text ""))

    (contains? line-sensitive-container-kinds container-kind)
    (normalize-line-endings-and-trailing-spaces (or text ""))

    :else
    (throw (ex-info "Unsupported container kind for whitespace normalization"
                    {:container-kind container-kind}))))

(defn container-norm-sha256
  "Computes `container_norm_sha256` for `container-kind` and container `text`."
  [container-kind ^String text]
  (sha256-string (normalize-whitespace container-kind text)))

(defn canonical-json
  "Serializes `data` via Cheshire and canonicalizes it per RFC 8785 (JCS) using
  `io.github.erdtman/java-json-canonicalization` (wrapping JSON primitives in a
  single-element array because `JsonCanonicalizer` expects an object or array
  at the root)."
  [data]
  (if (or (map? data) (sequential? data))
    (let [raw-json (json/generate-string data)
          canonicalizer (JsonCanonicalizer. ^String raw-json)]
      (.getEncodedString canonicalizer))
    (let [wrapped (json/generate-string [data])
          canonicalizer (JsonCanonicalizer. ^String wrapped)
          encoded (.getEncodedString canonicalizer)]
      (subs encoded 1 (dec (count encoded))))))

(def ^:private pretty-json-printer
  (json/create-pretty-printer
   {:indentation 2
    :indent-arrays? true
    :object-field-value-separator ": "}))

(defn- json-key-name
  [k]
  (cond
    (keyword? k) (if-let [ns-part (namespace k)]
                   (str ns-part "/" (name k))
                   (name k))
    :else (str k)))

(defn- sort-json-maps
  [data]
  (walk/postwalk
   (fn [x]
     (if (map? x)
       (into (sorted-map-by (fn [a b] (compare (json-key-name a) (json-key-name b)))) x)
       x))
   data))

(defn pretty-json
  "Serializes `data` as deterministic, key-sorted, 2-space pretty-printed JSON
  suitable for git diffs and PR review."
  [data]
  (json/generate-string (sort-json-maps data) {:pretty pretty-json-printer}))

(defn sha256-canonical-json
  "Returns `\"sha256:<64 lowercase hex>\"` over the RFC 8785 JCS UTF-8 encoding
  of `data`."
  [data]
  (sha256-string (canonical-json data)))
