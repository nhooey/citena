(ns citena.routes
  "Strictly pure, regex-free RFC 6570-style URL-pattern route table compiler,
  matcher, target expander, and privacy redactor built over `java.net.URI`.

  Security invariants:
  - `URI/.getRawPath()` is split on `/` *before* strict UTF-8 percent-decoding
    of each segment so `%2F`/`%5C` cannot smuggle path separators and
    `%2E%2E`/`..`/`.` traversal is rejected fail-closed.
  - `URI/.getRawFragment()` is strictly UTF-8 percent-decoded, rejecting
    malformed `%` escapes, NUL/control bytes, `%2F`/`%5C` separators, and
    `.`/`..` traversal fail-closed."
  (:require
   [citena.defaults :as defaults]
   [citena.privacy :as privacy]
   [citena.result :as result]
   [citena.schema :as schema]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.io ByteArrayOutputStream)
   (java.net URI URISyntaxException)
   (java.nio.charset StandardCharsets)))

(def ^:private layer->rank
  {:project 0
   :user 1
   :shipped 2})

(def ^:private host-kind->rank
  {:exact 0
   :suffix 1
   :any 2})

(def ^:private builtin-template-vars
  #{"scheme" "host" "path" "presentation_url"})

(defn- valid-var-char?
  [^long cp]
  (or (and (>= cp (int \a)) (<= cp (int \z)))
      (and (>= cp (int \A)) (<= cp (int \Z)))
      (and (>= cp (int \0)) (<= cp (int \9)))
      (== cp (int \_))
      (== cp (int \-))))

(defn- valid-var-name?
  [^String s]
  (and (string? s)
       (pos? (.length s))
       (let [first-cp (int (.charAt s 0))]
         (or (and (>= first-cp (int \a)) (<= first-cp (int \z)))
             (and (>= first-cp (int \A)) (<= first-cp (int \Z)))
             (== first-cp (int \_))))
       (loop [i 0
              n (.length s)]
         (if (< i n)
           (if (valid-var-char? (int (.charAt s i)))
             (recur (inc i) n)
             false)
           true))))

(defn- split-char
  "Splits `s` on literal char `sep` without regex, preserving empty segments."
  [^String s ^Character sep]
  (let [n (.length s)
        c (.charValue sep)]
    (loop [start 0
           acc (transient [])]
      (let [idx (.indexOf s (int c) start)]
        (if (neg? idx)
          (persistent! (conj! acc (subs s start n)))
          (recur (inc idx) (conj! acc (subs s start idx))))))))

(defn- hex-digit
  [^long ch]
  (cond
    (and (>= ch (int \0)) (<= ch (int \9))) (- ch (int \0))
    (and (>= ch (int \a)) (<= ch (int \f))) (+ 10 (- ch (int \a)))
    (and (>= ch (int \A)) (<= ch (int \F))) (+ 10 (- ch (int \A)))
    :else -1))

(defn- percent-decode-utf8
  "Strictly percent-decodes `s` as UTF-8 without regex, rejecting malformed `%`
  escapes and NUL (`%00`) bytes fail-closed."
  [^String s path]
  (let [n (.length s)
        out (ByteArrayOutputStream. n)]
    (loop [i 0]
      (if (< i n)
        (let [ch (.charAt s i)]
          (if (= ch \%)
            (if (> (+ i 2) (dec n))
              (result/err :routes/invalid-percent-encoding
                          (str "Truncated percent-encoding in URL: " (pr-str s))
                          path)
              (let [hi (hex-digit (int (.charAt s (inc i))))
                    lo (hex-digit (int (.charAt s (+ i 2))))]
                (if (or (neg? hi) (neg? lo))
                  (result/err :routes/invalid-percent-encoding
                              (str "Invalid hex digits in percent-encoding: " (pr-str s))
                              path)
                  (let [b (bit-or (bit-shift-left hi 4) lo)]
                    (if (zero? b)
                      (result/err :routes/invalid-url
                                  "NUL byte (%00) is forbidden in URL"
                                  path)
                      (do
                        (.write out b)
                        (recur (+ i 3))))))))
            (if (zero? (int ch))
              (result/err :routes/invalid-url "NUL byte is forbidden in URL" path)
              (let [bs (.getBytes (String/valueOf ch) StandardCharsets/UTF_8)]
                (.write out bs 0 (alength bs))
                (recur (inc i))))))
        (result/ok (String. (.toByteArray out) StandardCharsets/UTF_8))))))

(defn- parse-host-template
  [^String raw-host base-path]
  (if-not (and (string? raw-host) (pos? (.length raw-host)))
    (result/err :routes/malformed-template "Route host must be a non-empty string" (conj base-path :host))
    (let [h (string/lower-case raw-host)]
      (cond
        (or (not (neg? (.indexOf h (int \/))))
            (not (neg? (.indexOf h (int \?))))
            (not (neg? (.indexOf h (int \#))))
            (not (neg? (.indexOf h (int \space)))))
        (result/err :routes/malformed-template
                    (str "Route host contains invalid characters: " (pr-str raw-host))
                    (conj base-path :host))

        (= "*" h)
        (result/ok {:kind :any})

        (string/starts-with? h "*.")
        (let [suffix (subs h 2)]
          (if (or (empty? suffix)
                  (not (neg? (.indexOf suffix (int \*))))
                  (string/starts-with? suffix ".")
                  (string/ends-with? suffix "."))
            (result/err :routes/malformed-template
                        (str "Invalid wildcard host template: " (pr-str raw-host))
                        (conj base-path :host))
            (result/ok {:kind :suffix :suffix suffix})))

        (not (neg? (.indexOf h (int \*))))
        (result/err :routes/malformed-template
                    (str "Wildcard '*' in host is only allowed as '*' or '*.suffix': " (pr-str raw-host))
                    (conj base-path :host))

        :else
        (result/ok {:kind :exact :host h})))))

(defn- parse-path-segment-template
  [^String seg idx total base-path]
  (let [has-open? (not (neg? (.indexOf seg (int \{))))
        has-close? (not (neg? (.indexOf seg (int \}))))]
    (cond
      (and (not has-open?) (not has-close?))
      (if (or (= "." seg) (= ".." seg))
        (result/err :routes/malformed-template
                    (str "Path template must not contain traversal segment: " (pr-str seg))
                    (conj base-path :path))
        (result/ok {:kind :literal :value seg}))

      (and (string/starts-with? seg "{*") (string/ends-with? seg "}"))
      (let [vname (subs seg 2 (dec (.length seg)))]
        (cond
          (not= idx (dec total))
          (result/err :routes/non-trailing-wildcard
                      (str "Multi-segment wildcard " (pr-str seg) " must be the final path segment")
                      (conj base-path :path))

          (not (valid-var-name? vname))
          (result/err :routes/malformed-template
                      (str "Invalid wildcard variable name in path segment: " (pr-str seg))
                      (conj base-path :path))

          :else
          (result/ok {:kind :multi :var vname})))

      (and (string/starts-with? seg "{") (string/ends-with? seg "}"))
      (let [vname (subs seg 1 (dec (.length seg)))]
        (if (valid-var-name? vname)
          (result/ok {:kind :single :var vname})
          (result/err :routes/malformed-template
                      (str "Invalid capture variable name in path segment: " (pr-str seg))
                      (conj base-path :path))))

      :else
      (result/err :routes/malformed-template
                  (str "Malformed path segment template: " (pr-str seg))
                  (conj base-path :path)))))

(defn- parse-path-template
  [^String raw-path base-path]
  (if-not (and (string? raw-path) (string/starts-with? raw-path "/"))
    (result/err :routes/malformed-template
                (str "Route path template must start with '/': " (pr-str raw-path))
                (conj base-path :path))
    (let [raw-segs (if (= "/" raw-path)
                     []
                     (split-char (subs raw-path 1) \/))
          total (count raw-segs)]
      (result/collect
       (map-indexed (fn [idx seg]
                      (parse-path-segment-template seg idx total base-path))
                    raw-segs)))))

(defn- parse-query-bindings
  [query-map base-path]
  (if (empty? query-map)
    (result/ok [])
    (result/collect
     (map (fn [[k v]]
            (let [k-str (if (keyword? k) (name k) (str k))
                  v-str (str v)
                  has-open? (not (neg? (.indexOf v-str (int \{))))
                  has-close? (not (neg? (.indexOf v-str (int \}))))]
              (cond
                (and (not has-open?) (not has-close?))
                (result/ok {:key k-str :kind :literal :value v-str})

                (and (string/starts-with? v-str "{") (string/ends-with? v-str "}"))
                (let [vname (subs v-str 1 (dec (.length v-str)))]
                  (if (valid-var-name? vname)
                    (result/ok {:key k-str :kind :capture :var vname})
                    (result/err :routes/malformed-template
                                (str "Invalid query capture variable: " (pr-str v-str))
                                (conj base-path :query k-str))))

                :else
                (result/err :routes/malformed-template
                            (str "Malformed query binding template: " (pr-str v-str))
                            (conj base-path :query k-str)))))
          (sort-by (comp str key) query-map)))))

(defn- parse-brace-tokens
  "Parses a template string containing `{var}` placeholders into a vector of
  `{:kind :literal :value s}` and `{:kind :var :var name}` tokens without regex."
  [^String tpl label path]
  (let [n (.length tpl)]
    (loop [i 0
           tokens []]
      (if (< i n)
        (let [open (.indexOf tpl (int \{) i)
              close (.indexOf tpl (int \}) i)]
          (cond
            (and (not (neg? close)) (or (neg? open) (< close open)))
            (result/err :routes/malformed-template
                        (str "Unmatched '}' in " label ": " (pr-str tpl))
                        path)

            (neg? open)
            (result/ok (conj tokens {:kind :literal :value (subs tpl i n)}))

            :else
            (let [end-brace (.indexOf tpl (int \}) (inc open))]
              (if (neg? end-brace)
                (result/err :routes/malformed-template
                            (str "Unclosed '{' in " label ": " (pr-str tpl))
                            path)
                (let [vname (subs tpl (inc open) end-brace)
                      before (when (> open i) {:kind :literal :value (subs tpl i open)})
                      tokens' (if before (conj tokens before) tokens)]
                  (if-not (valid-var-name? vname)
                    (result/err :routes/malformed-template
                                (str "Invalid placeholder name in " label ": " (pr-str tpl))
                                path)
                    (recur (inc end-brace) (conj tokens' {:kind :var :var vname}))))))))
        (result/ok tokens)))))

(defn- has-control-char?
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (< i n)
        (let [cp (int (.charAt s i))]
          (if (or (< cp 0x20) (== cp 0x7F))
            true
            (recur (inc i))))
        false))))

(defn- parse-fragment-template
  [raw-fragment base-path]
  (if (nil? raw-fragment)
    (result/ok nil)
    (let [frag-path (conj base-path :fragment)]
      (cond
        (not (and (string? raw-fragment) (pos? (.length ^String raw-fragment))))
        (result/err :routes/malformed-template
                    "Route fragment template must be a non-empty string"
                    frag-path)

        (or (not (neg? (.indexOf ^String raw-fragment (int \#))))
            (not (neg? (.indexOf ^String raw-fragment (int \/))))
            (not (neg? (.indexOf ^String raw-fragment (int \\))))
            (has-control-char? raw-fragment))
        (result/err :routes/malformed-template
                    (str "Route fragment template contains forbidden characters: " (pr-str raw-fragment))
                    frag-path)

        :else
        (result/bind
         (parse-brace-tokens raw-fragment "fragment template" frag-path)
         (fn [tokens]
           (if (some (fn [[a b]] (and (= :var (:kind a)) (= :var (:kind b))))
                     (partition 2 1 tokens))
             (result/err :routes/malformed-template
                         (str "Adjacent capture variables in fragment template must be separated by literal text: "
                              (pr-str raw-fragment))
                         frag-path)
             (result/ok tokens))))))))

(defn- parse-target-template
  [^String tpl known-vars path]
  (result/bind
   (parse-brace-tokens tpl "target template" path)
   (fn [tokens]
     (if-let [unknown (some (fn [{:keys [kind var]}]
                              (when (and (= :var kind) (not (contains? known-vars var)))
                                var))
                            tokens)]
       (result/err :routes/unknown-template-var
                   (str "Target template references uncaptured variable '{" unknown "}'")
                   path)
       (result/ok tokens)))))

(defn- compile-targets
  [target-map known-vars base-path]
  (if (empty? target-map)
    (result/ok {})
    (reduce (fn [acc k]
              (result/bind acc
                           (fn [m]
                             (let [k-str (if (keyword? k) (name k) (str k))
                                   tpl (str (get target-map k))]
                               (result/map-ok
                                (parse-target-template tpl known-vars (conj base-path :target k-str))
                                #(assoc m k-str %))))))
            (result/ok {})
            (sort-by str (keys target-map)))))

(defn- check-duplicate-vars
  [segments query-bindings fragment-tokens base-path]
  (let [all-vars (concat (keep :var segments)
                         (keep :var query-bindings)
                         (keep :var fragment-tokens))]
    (loop [remaining all-vars
           seen #{}]
      (if-let [v (first remaining)]
        (if (contains? seen v)
          (result/err :routes/duplicate-variable
                      (str "Duplicate capture variable '{" v "}' in route template")
                      base-path)
          (recur (rest remaining) (conj seen v)))
        (result/ok seen)))))

(defn- specificity-tuple
  [route-id layer host-spec segments fragment-tokens]
  (let [layer-rank (get layer->rank (or layer :shipped) 2)
        host-rank (get host-kind->rank (:kind host-spec) 2)
        neg-suffix-len (if (= :suffix (:kind host-spec))
                         (- (count (:suffix host-spec)))
                         0)
        literal-prefix (count (take-while #(= :literal (:kind %)) segments))
        wildcard-count (count (filter #(not= :literal (:kind %)) segments))
        has-multi? (if (some #(= :multi (:kind %)) segments) 1 0)
        fragment-rank (if (seq fragment-tokens) 0 1)
        neg-fragment-lit-len (- (reduce + 0 (map (comp count :value)
                                                 (filter #(= :literal (:kind %)) fragment-tokens))))
        fragment-var-count (count (filter #(= :var (:kind %)) fragment-tokens))]
    [layer-rank host-rank neg-suffix-len (- literal-prefix) wildcard-count has-multi?
     fragment-rank neg-fragment-lit-len fragment-var-count route-id]))

(defn compile-route-rule
  "Validates and compiles a single route rule map under `route-id`."
  [route-id raw-rule]
  (let [rid (if (keyword? route-id) (name route-id) (str route-id))
        base-path [:routes rid]
        decoded (schema/decode :citena/RouteRule raw-rule)]
    (result/let-ok [rule (result/map-error-path (schema/validate :citena/RouteRule decoded) base-path)
                    host-spec (parse-host-template (:host rule) base-path)
                    segments (parse-path-template (:path rule) base-path)
                    query-bindings (parse-query-bindings (:query rule) base-path)
                    fragment-tokens (parse-fragment-template (:fragment rule) base-path)
                    captured-vars (check-duplicate-vars segments query-bindings fragment-tokens base-path)
                    targets (compile-targets (:target rule)
                                             (into builtin-template-vars captured-vars)
                                             base-path)]
      (let [layer (or (:layer rule) :shipped)
            schemes (set (map name (or (:schemes rule) [:https])))]
        (result/ok {:route_id rid
                    :layer layer
                    :schemes schemes
                    :host-spec host-spec
                    :segments segments
                    :query-bindings query-bindings
                    :fragment-tokens fragment-tokens
                    :provider (:provider rule)
                    :witness_kind (:witness_kind rule)
                    :targets targets
                    :private (boolean (:private rule))
                    :specificity (specificity-tuple rid layer host-spec segments fragment-tokens)})))))

(defn compile-route-table
  "Validates and compiles a route table map (`{:routes {id rule}}` or direct
  `{id rule}` map) into a deterministically ordered compiled route table."
  [route-table]
  (cond
    (and (map? route-table) (true? (::compiled? route-table)))
    (result/ok route-table)

    (not (map? route-table))
    (result/err :routes/invalid-table "Route table must be a map" [:routes])

    :else
    (let [raw-routes (if (contains? route-table :routes)
                       (:routes route-table)
                       (if (contains? route-table "routes")
                         (get route-table "routes")
                         route-table))]
      (if-not (map? raw-routes)
        (result/err :routes/invalid-table "Route table :routes must be a map" [:routes])
        (result/let-ok [compiled (result/collect
                                  (map (fn [rid]
                                         (compile-route-rule rid (get raw-routes rid)))
                                       (sort-by str (keys raw-routes))))]
          (result/ok {::compiled? true
                      :routes (vec (sort-by :specificity compiled))}))))))

(defn- decode-and-check-segment
  [^String raw-seg]
  (result/bind (percent-decode-utf8 raw-seg [:url :path])
               (fn [^String decoded]
                 (cond
                   (or (not (neg? (.indexOf decoded (int \/))))
                       (not (neg? (.indexOf decoded (int \\)))))
                   (result/err :routes/path-traversal
                               (str "Encoded path separator is forbidden in URL segment: " (pr-str raw-seg))
                               [:url :path])

                   (or (= ".." decoded) (= "." decoded))
                   (result/err :routes/path-traversal
                               (str "Path traversal segment is forbidden in URL: " (pr-str raw-seg))
                               [:url :path])

                   :else
                   (result/ok decoded)))))

(defn- parse-raw-query
  [^String raw-query]
  (if (or (nil? raw-query) (empty? raw-query))
    (result/ok {})
    (reduce (fn [acc ^String pair]
              (result/bind acc
                           (fn [m]
                             (if (empty? pair)
                               (result/ok m)
                               (let [eq (.indexOf pair (int \=))
                                     raw-k (if (neg? eq) pair (subs pair 0 eq))
                                     raw-v (if (neg? eq) "" (subs pair (inc eq)))]
                                 (result/let-ok [k (percent-decode-utf8 raw-k [:url :query])
                                                 v (percent-decode-utf8 raw-v [:url :query])]
                                   (result/ok (assoc m k v))))))))
            (result/ok {})
            (split-char raw-query \&))))

(defn- parse-raw-fragment
  [^String raw-fragment]
  (if (nil? raw-fragment)
    (result/ok nil)
    (result/bind
     (percent-decode-utf8 raw-fragment [:url :fragment])
     (fn [^String decoded]
       (cond
         (or (not (neg? (.indexOf decoded (int \/))))
             (not (neg? (.indexOf decoded (int \\)))))
         (result/err :routes/path-traversal
                     (str "Path separator is forbidden in URL fragment: " (pr-str raw-fragment))
                     [:url :fragment])

         (or (= ".." decoded) (= "." decoded))
         (result/err :routes/path-traversal
                     (str "Path traversal token is forbidden in URL fragment: " (pr-str raw-fragment))
                     [:url :fragment])

         (has-control-char? decoded)
         (result/err :routes/invalid-url
                     (str "Control character is forbidden in URL fragment: " (pr-str raw-fragment))
                     [:url :fragment])

         :else
         (result/ok decoded))))))

(defn parse-url
  "Parses `url-str` strictly via `java.net.URI`, splitting `URI/.getRawPath()`
  on `/` *before* UTF-8 percent-decoding each segment, strictly decoding
  `URI/.getRawFragment()`, and rejecting `%2F`, `%5C`, `..`, `%2E%2E`, `.`,
  control bytes, and `%00` fail-closed."
  [url-str]
  (if-not (and (string? url-str) (not (string/blank? url-str)))
    (result/err :routes/invalid-url "URL must be a non-empty string" [:url])
    (try
      (let [uri (URI. url-str)
            scheme (some-> (.getScheme uri) string/lower-case)
            host (some-> (.getHost uri) string/lower-case)]
        (cond
          (or (nil? scheme) (empty? scheme))
          (result/err :routes/invalid-url (str "URL is missing scheme: " (pr-str url-str)) [:url])

          (or (nil? host) (empty? host))
          (result/err :routes/invalid-url (str "URL is missing host: " (pr-str url-str)) [:url])

          :else
          (let [raw-path (or (.getRawPath uri) "/")
                trimmed-path (if (and (> (.length raw-path) 1)
                                      (string/ends-with? raw-path "/"))
                               (subs raw-path 0 (dec (.length raw-path)))
                               raw-path)
                raw-segs (cond
                           (or (empty? trimmed-path) (= "/" trimmed-path)) []
                           (string/starts-with? trimmed-path "/") (split-char (subs trimmed-path 1) \/)
                           :else (split-char trimmed-path \/))]
            (result/let-ok [segs (result/collect (map decode-and-check-segment raw-segs))
                            query (parse-raw-query (.getRawQuery uri))
                            fragment (parse-raw-fragment (.getRawFragment uri))]
              (result/ok (medley/assoc-some
                          {:scheme scheme
                           :host host
                           :segments segs
                           :path (str "/" (string/join "/" segs))
                           :query query
                           :presentation_url url-str}
                          :fragment fragment))))))
      (catch URISyntaxException ex
        (result/err :routes/invalid-url
                    (str "Malformed URL " (pr-str url-str) ": " (.getMessage ex))
                    [:url])))))

(defn- host-matches?
  [{:keys [kind host suffix]} ^String actual-host]
  (case kind
    :any true
    :exact (= host actual-host)
    :suffix (and (> (count actual-host) (inc (count suffix)))
                 (string/ends-with? actual-host (str "." suffix)))
    false))

(defn- match-segments
  [tpl-segments url-segments]
  (let [n-tpl (count tpl-segments)
        n-url (count url-segments)
        last-multi? (and (pos? n-tpl) (= :multi (:kind (peek tpl-segments))))]
    (cond
      (and (not last-multi?) (not= n-tpl n-url))
      nil

      (and last-multi?
           (if (= 1 n-tpl)
             false
             (< n-url n-tpl)))
      nil

      :else
      (loop [i 0
             params {}]
        (if (< i n-tpl)
          (let [{:keys [kind value var]} (nth tpl-segments i)]
            (case kind
              :literal
              (when (= value (nth url-segments i))
                (recur (inc i) params))

              :single
              (recur (inc i) (assoc params var (nth url-segments i)))

              :multi
              (assoc params var (string/join "/" (subvec url-segments i)))))
          params)))))

(defn- match-query
  [query-bindings url-query params]
  (reduce (fn [acc {:keys [key kind value var]}]
            (if-let [actual (get url-query key)]
              (case kind
                :literal (if (= value actual) acc (reduced nil))
                :capture (assoc acc var actual))
              (reduced nil)))
          params
          query-bindings))

(defn- match-fragment
  [fragment-tokens ^String url-fragment params]
  (cond
    (nil? fragment-tokens)
    params

    (or (nil? url-fragment) (empty? url-fragment))
    nil

    :else
    (let [n-tokens (count fragment-tokens)
          frag-len (.length url-fragment)]
      (loop [idx 0
             pos 0
             acc params]
        (if (< idx n-tokens)
          (let [{:keys [kind value var]} (nth fragment-tokens idx)]
            (case kind
              :literal
              (let [vlen (.length ^String value)]
                (when (and (<= (+ pos vlen) frag-len)
                           (.regionMatches url-fragment pos ^String value 0 vlen))
                  (recur (inc idx) (+ pos vlen) acc)))

              :var
              (if (= idx (dec n-tokens))
                (when (< pos frag-len)
                  (assoc acc var (subs url-fragment pos frag-len)))
                (let [^String next-lit (:value (nth fragment-tokens (inc idx)))
                      found (.indexOf url-fragment next-lit (inc pos))]
                  (when (not (neg? found))
                    (recur (inc idx) found (assoc acc var (subs url-fragment pos found))))))))
          (when (= pos frag-len)
            acc))))))

(defn- expand-target-tokens
  [tokens vars]
  (let [sb (StringBuilder.)]
    (doseq [{:keys [kind value var]} tokens]
      (.append sb (if (= :literal kind) value (get vars var ""))))
    (.toString sb)))

(defn- match-compiled-route
  [route {:keys [scheme host segments path query fragment presentation_url]}]
  (when (and (contains? (:schemes route) scheme)
             (host-matches? (:host-spec route) host))
    (when-let [path-params (match-segments (:segments route) segments)]
      (when-let [query-params (match-query (:query-bindings route) query path-params)]
        (when-let [all-params (match-fragment (:fragment-tokens route) fragment query-params)]
          (let [tpl-vars (merge {"scheme" scheme
                                 "host" host
                                 "path" path
                                 "presentation_url" presentation_url}
                                all-params)
                target (reduce-kv (fn [acc k tokens]
                                    (assoc acc k (expand-target-tokens tokens tpl-vars)))
                                  {}
                                  (:targets route))]
            (medley/assoc-some
             {:route_id (:route_id route)
              :layer (:layer route)
              :provider (:provider route)
              :params all-params
              :presentation_url presentation_url
              :target target
              :private (:private route)}
             :witness_kind (:witness_kind route))))))))

(defn redact-route-match
  "Redacts private route host/path/target details unless `:show-private true`."
  ([match]
   (redact-route-match match {}))
  ([match opts]
   (if (or (not (true? (:private match)))
           (privacy/show-private? opts))
     match
     (let [placeholder (or (:redacted-path-placeholder opts)
                           (:redacted_path_placeholder (defaults/section :privacy)))]
       (-> match
           (assoc :presentation_url placeholder
                  :params (update-vals (:params match) (constantly placeholder))
                  :target (update-vals (:target match) (constantly placeholder))
                  :redacted true))))))

(defn resolve-route-table
  "Merges shipped `resources/citena/routes.yaml` with optional `:user-routes`
  and `:project-routes` layers and compiles the resulting route table."
  ([]
   (resolve-route-table {}))
  ([opts]
   (if (some? (:routes opts))
     (compile-route-table (:routes opts))
     (result/bind (defaults/shipped-routes)
                  (fn [shipped]
                    (let [merged (defaults/merge-layered-routes
                                  shipped
                                  (:user-routes opts)
                                  (:project-routes opts))]
                      (compile-route-table merged)))))))

(defn match-url
  "Matches `url-str` against `route-table` (compiled or raw map), returning a
  `citena.result` envelope with `{:route_id :layer :provider :witness_kind
  :params :presentation_url :target :private}`."
  ([route-table url-str]
   (match-url route-table url-str {}))
  ([route-table url-str opts]
   (result/let-ok [compiled (compile-route-table route-table)
                   parsed (parse-url url-str)]
     (if-let [matched (some #(match-compiled-route % parsed) (:routes compiled))]
       (result/ok (redact-route-match matched opts))
       (result/err :routes/no-match
                   (str "No route matched URL: " url-str)
                   [:url])))))
