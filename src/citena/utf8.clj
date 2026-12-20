(ns citena.utf8
  "Pure strict UTF-8 decoding rejecting malformed or unmappable byte sequences."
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
