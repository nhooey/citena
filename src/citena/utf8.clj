(ns citena.utf8
  "Pure strict UTF-8 decoding, UTF-16-to-UTF-8 byte offset tables, and
  surrogate-safe string truncation helpers."
  (:require
   [citena.result :as result])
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

(defn surrogate-safe-preview
  "Truncates `s` to at most `max-chars` UTF-16 code units without splitting a
  UTF-16 surrogate pair, appending `\"...\"` when truncated."
  [s max-chars]
  (let [^String text (or s "")]
    (if (<= (.length text) (int max-chars))
      text
      (let [cut (int max-chars)
            safe-cut (if (and (pos? cut)
                              (Character/isHighSurrogate (.charAt text (dec cut)))
                              (Character/isLowSurrogate (.charAt text cut)))
                       (dec cut)
                       cut)]
        (str (subs text 0 safe-cut) "...")))))
