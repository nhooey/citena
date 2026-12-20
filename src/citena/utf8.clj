(ns citena.utf8
  "Pure strict UTF-8 decoding, UTF-16-to-UTF-8 byte offset tables,
  surrogate-safe boundary snapping and truncation, line-ending normalization,
  and pure literal substring helpers."
  (:require
   [citena.result :as result]
   [clojure.string :as string])
  (:import
   (java.nio ByteBuffer)
   (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)))

(defn decode-strict
  "Strictly decodes `raw-bytes` as UTF-8, rejecting malformed or unmappable
  byte sequences with a structured `citena.result` error."
  ([raw-bytes]
   (decode-strict raw-bytes {}))
  ([^bytes raw-bytes {:keys [error-code error-prefix]
                      :or {error-code :utf8/invalid
                           error-prefix "Input is not valid UTF-8"}}]
   (try
     (let [decoder (-> StandardCharsets/UTF_8
                       (.newDecoder)
                       (.onMalformedInput CodingErrorAction/REPORT)
                       (.onUnmappableCharacter CodingErrorAction/REPORT))]
       (result/ok (.toString (.decode decoder (ByteBuffer/wrap raw-bytes)))))
     (catch CharacterCodingException ex
       (result/err error-code
                   (str error-prefix ": " (.getMessage ex)))))))

(defn utf16->utf8-table
  "Builds an int array mapping each UTF-16 char offset in `text` `[0..len]`
  to its exact UTF-8 byte offset."
  ^ints [^String text]
  (let [n (.length text)
        table (int-array (inc n))]
    (loop [i 0
           b 0]
      (if (< i n)
        (let [ch (.charAt text i)]
          (aset table i b)
          (cond
            (< (int ch) 0x80)
            (recur (inc i) (inc b))

            (< (int ch) 0x800)
            (recur (inc i) (+ b 2))

            (and (Character/isHighSurrogate ch)
                 (< (inc i) n)
                 (Character/isLowSurrogate (.charAt text (inc i))))
            (do
              (aset table (inc i) b)
              (recur (+ i 2) (+ b 4)))

            :else
            (recur (inc i) (+ b 3))))
        (do
          (aset table n b)
          table)))))

(defn snap-start-forward
  "Clamps `idx` to `[0, (.length s)]` and advances past a trailing UTF-16 low
  surrogate so slicing from the returned index never splits a surrogate pair."
  ^long [^String s idx]
  (let [len (.length s)
        i (max 0 (min len (int idx)))]
    (if (and (pos? i)
             (< i len)
             (Character/isLowSurrogate (.charAt s i))
             (Character/isHighSurrogate (.charAt s (dec i))))
      (inc i)
      i)))

(defn snap-end-back
  "Clamps `idx` to `[0, (.length s)]` and backs up before a trailing UTF-16 low
  surrogate so slicing up to the returned index never splits a surrogate pair."
  ^long [^String s idx]
  (let [len (.length s)
        i (max 0 (min len (int idx)))]
    (if (and (pos? i)
             (< i len)
             (Character/isLowSurrogate (.charAt s i))
             (Character/isHighSurrogate (.charAt s (dec i))))
      (dec i)
      i)))

(defn surrogate-safe-preview
  "Truncates `s` to at most `max-chars` UTF-16 code units without splitting a
  UTF-16 surrogate pair, appending `\"...\"` when truncated."
  [s max-chars]
  (let [^String text (or s "")]
    (if (<= (.length text) (int max-chars))
      text
      (str (subs text 0 (snap-end-back text max-chars)) "..."))))

(defn normalize-line-endings
  "Normalizes CRLF and CR line endings in `text` to LF (`\"\\n\"`)."
  ^String [text]
  (-> (or text "")
      (string/replace "\r\n" "\n")
      (string/replace "\r" "\n")))

(defn find-all-indices
  "Returns a vector of all UTF-16 start indices where literal `needle` occurs
  in `haystack` starting at `from-idx` (default `0`)."
  ([^String haystack ^String needle]
   (find-all-indices haystack needle 0))
  ([^String haystack ^String needle from-idx]
   (if (empty? needle)
     []
     (loop [pos (int from-idx)
            acc []]
       (let [hit (.indexOf haystack needle pos)]
         (if (neg? hit)
           acc
           (recur (inc hit) (conj acc hit))))))))

(defn prefix-matches?
  "Returns true when `prefix` is empty or matches `text` immediately ending at
  UTF-16 offset `start-idx`."
  [^String text ^long start-idx ^String prefix]
  (or (empty? prefix)
      (let [plen (.length prefix)]
        (and (>= start-idx plen)
             (.regionMatches text (int (- start-idx plen)) prefix 0 plen)))))

(defn suffix-matches?
  "Returns true when `suffix` is empty or matches `text` immediately starting
  at UTF-16 offset `end-idx`."
  [^String text ^long end-idx ^String suffix]
  (or (empty? suffix)
      (.startsWith text suffix (int end-idx))))
