(ns citena.shell.containment
  "Shared path/symlink containment via `babashka.fs/real-path` (never
  `fs/canonicalize`) and TOCTOU-free streaming bounded file reads via
  `Files/newInputStream`."
  (:require
   [babashka.fs :as bfs]
   [citena.result :as result]
   [clojure.string :as string])
  (:import
   (java.io ByteArrayOutputStream IOException InputStream)
   (java.nio.file Files NoSuchFileException OpenOption Path)))

(def nofollow-opts
  "Option map instructing `babashka.fs` predicates to pass
  `LinkOption/NOFOLLOW_LINKS`."
  {:nofollow-links true})

(def ^"[Ljava.nio.file.OpenOption;" empty-open-opts
  "Empty `OpenOption[]` reused across NIO stream and file-write calls."
  (into-array OpenOption []))

(defn allowed-target?
  "Returns true when `target` is inside `canonical-root` or any Path in
  `allowed-roots`."
  [^Path target ^Path canonical-root allowed-roots]
  (or (bfs/starts-with? target canonical-root)
      (boolean (some #(bfs/starts-with? target ^Path %) allowed-roots))))

(defn canonical-dir
  "Resolves an existing directory via `fs/real-path` (never `fs/canonicalize`),
  returning a `citena.result` holding its canonical `Path`."
  [raw-path err-code label]
  (try
    (let [p (bfs/real-path (bfs/path raw-path))]
      (if (bfs/directory? p)
        (result/ok p)
        (result/err err-code (str label " is not a directory: " raw-path))))
    (catch NoSuchFileException _
      (result/err err-code (str label " does not exist: " raw-path)))
    (catch IOException ex
      (result/err err-code (str "Failed to resolve " label " " raw-path ": " (.getMessage ex))))))

(defn check-symlink
  "Verifies that symbolic link `link-path` (including dangling links) stays
  contained under `canonical-root` or `allowed-roots`."
  [^Path link-path ^Path canonical-root allowed-roots
   {:keys [raw-rel symlink-code symlink-msg dangling-msg io-code io-prefix dangling-ok-nil?]}]
  (try
    (let [real (bfs/real-path link-path)]
      (if (allowed-target? real canonical-root allowed-roots)
        (result/ok real)
        (result/err symlink-code symlink-msg)))
    (catch NoSuchFileException _
      (let [target (bfs/normalize (bfs/path (bfs/parent link-path) (bfs/read-link link-path)))]
        (if (allowed-target? target canonical-root allowed-roots)
          (result/ok (when-not dangling-ok-nil? target))
          (result/err symlink-code (or dangling-msg symlink-msg)))))
    (catch IOException ex
      (result/err io-code (str io-prefix raw-rel ": " (.getMessage ex))))))

(defn walk-contained-segments
  "Walks every `/` segment of already-normalized `norm-rel` from
  `canonical-root`, checking each intermediate segment for path or symlink
  escapes against `canonical-root` and `allowed-roots`."
  [^Path canonical-root allowed-roots norm-rel
   {:keys [raw-rel must-exist? escape-code escape-msg symlink-code symlink-msg
           dangling-msg io-code io-prefix]}]
  (let [segments (string/split norm-rel #"/+")
        sym-opts {:raw-rel raw-rel
                  :symlink-code symlink-code
                  :symlink-msg symlink-msg
                  :dangling-msg dangling-msg
                  :io-code io-code
                  :io-prefix io-prefix
                  :dangling-ok-nil? (boolean must-exist?)}]
    (loop [cur canonical-root
           remaining segments]
      (if-let [seg (first remaining)]
        (let [nxt (bfs/path cur seg)
              norm-nxt (bfs/normalize nxt)]
          (cond
            (not (allowed-target? norm-nxt canonical-root allowed-roots))
            (result/err escape-code escape-msg)

            (bfs/sym-link? nxt)
            (let [sym-res (check-symlink nxt canonical-root allowed-roots sym-opts)]
              (cond
                (result/err? sym-res) sym-res
                (nil? (:value sym-res)) (result/ok nil)
                :else (recur (:value sym-res) (rest remaining))))

            (and must-exist? (not (bfs/exists? nxt nofollow-opts)))
            (result/ok nil)

            :else
            (recur nxt (rest remaining))))
        (if must-exist?
          (try
            (let [real (bfs/real-path cur)]
              (if (allowed-target? real canonical-root allowed-roots)
                (result/ok real)
                (result/err symlink-code symlink-msg)))
            (catch NoSuchFileException _
              (result/ok nil))
            (catch IOException ex
              (result/err io-code (str io-prefix raw-rel ": " (.getMessage ex)))))
          (result/ok {:rel norm-rel
                      :target cur}))))))

(defn stream-bounded-file
  "Streams `path` in 8 KiB chunks via `Files/newInputStream`, enforcing
  `max-bytes` without a TOCTOU `Files/size` pre-check."
  [^Path path max-bytes {:keys [on-chunk on-complete on-exceed]}]
  (with-open [^InputStream in (Files/newInputStream path empty-open-opts)]
    (let [buf (byte-array 8192)
          cap (long max-bytes)]
      (loop [total 0]
        (let [n (.read in buf)]
          (cond
            (neg? n)
            (on-complete)

            (> (+ total (long n)) cap)
            (on-exceed cap)

            :else
            (do
              (on-chunk buf n)
              (recur (+ total (long n))))))))))

(defn read-bounded-bytes
  "Streams `path` into a `byte[]` enforcing `max-bytes`, returning a
  `citena.result`."
  [^Path path max-bytes err-code exceed-msg-fn]
  (let [out (ByteArrayOutputStream.)]
    (stream-bounded-file
     path
     max-bytes
     {:on-chunk (fn [^bytes buf ^long n] (.write out buf 0 (int n)))
      :on-complete (fn [] (result/ok (.toByteArray out)))
      :on-exceed (fn [cap] (result/err err-code (exceed-msg-fn cap)))})))
