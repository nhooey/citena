(ns citena.path
  "Pure relative POSIX path validation and normalization shared across pure
  emission and read-only source containment boundaries."
  (:require
   [citena.result :as result]
   [clojure.string :as string]))

(defn normalize-relative-path
  "Validates and normalizes a relative POSIX path, rejecting non-strings, blank
  strings, NUL bytes, CR/LF control characters, leading slashes, Windows drive
  prefixes, `..` traversal segments, and optionally directory suffixes (`/`,
  `.`, `/.`).

  Options:
  - `:invalid-code` — error keyword for malformed/empty paths (default `:path/invalid`).
  - `:escape-code` — error keyword for absolute, drive, or traversal escapes (default `:path/escape`).
  - `:nul-code` — error keyword for NUL bytes (defaults to `:escape-code`).
  - `:label` — human-readable subject prefix (default `\"Path\"`).
  - `:reject-directory-suffix?` — reject trailing `/`, `.`, or `/.` (default `false`)."
  ([raw-path]
   (normalize-relative-path raw-path {}))
  ([raw-path {:keys [invalid-code escape-code nul-code label reject-directory-suffix?]
              :or {invalid-code :path/invalid
                   escape-code :path/escape
                   label "Path"
                   reject-directory-suffix? false}}]
   (let [eff-nul-code (or nul-code escape-code)]
     (cond
       (not (string? raw-path))
       (result/err invalid-code
                   (str label " must be a string, got " (pr-str raw-path)))

       (string/blank? raw-path)
       (result/err invalid-code (str label " must not be blank"))

       (not (neg? (.indexOf ^String raw-path 0)))
       (result/err eff-nul-code (str label " must not contain NUL bytes"))

       (re-find #"[\r\n]" raw-path)
       (result/err invalid-code (str label " must not contain control characters"))

       :else
       (let [posix (string/replace raw-path "\\" "/")]
         (cond
           (string/starts-with? posix "/")
           (result/err escape-code
                       (str label " must be relative, not absolute: " raw-path))

           (re-find #"^[A-Za-z]:" posix)
           (result/err escape-code
                       (str label " must not contain a drive prefix: " raw-path))

           (and reject-directory-suffix?
                (or (string/ends-with? posix "/")
                    (= "." posix)
                    (string/ends-with? posix "/.")))
           (result/err invalid-code
                       (str label " must reference a file, not a directory: " raw-path))

           :else
           (let [segments (string/split posix #"/+")
                 has-traversal? (boolean (some #(= ".." %) segments))
                 cleaned (vec (remove #(or (empty? %) (= "." %)) segments))]
             (cond
               has-traversal?
               (result/err escape-code
                           (str label " must not traverse parent directories (..): " raw-path))

               (empty? cleaned)
               (result/err invalid-code
                           (str label " resolves to empty relative path: " raw-path))

               :else
               (result/ok (string/join "/" cleaned))))))))))
