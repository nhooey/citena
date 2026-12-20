(ns citena.result
  "Pure errors-as-values result envelope shared across core citena namespaces.")

(defn error
  "Constructs a structured error map with required `:code`, `:message`, and
  vector `:path`, plus optional `:span`."
  ([code message]
   (error code message [] nil))
  ([code message path]
   (error code message path nil))
  ([code message path span]
   (cond-> {:code code
            :message message
            :path (vec path)}
     (some? span) (assoc :span span))))

(defn ok
  "Wraps `value` in a successful result envelope."
  [value]
  {:ok true
   :value value})

(defn errors
  "Wraps a collection of structured error maps in a failed result envelope."
  [es]
  {:ok false
   :errors (vec es)})

(defn err
  "Constructs a failed result envelope containing a single structured error."
  ([code message]
   (errors [(error code message)]))
  ([code message path]
   (errors [(error code message path)]))
  ([code message path span]
   (errors [(error code message path span)])))

(defn ok?
  "Returns true when `result` represents success."
  [result]
  (true? (:ok result)))

(defn err?
  "Returns true when `result` represents failure."
  [result]
  (false? (:ok result)))

(defn map-ok
  "Applies `f` to `:value` when `result` is ok; otherwise returns `result`."
  [result f]
  (if (ok? result)
    (ok (f (:value result)))
    result))

(defn bind
  "Passes `:value` to result-returning `f` when `result` is ok; otherwise returns `result`."
  [result f]
  (if (ok? result)
    (f (:value result))
    result))

(defmacro let-ok
  "Monadic short-circuiting `let` over `citena.result` envelopes.

  Each binding pair binds `lhs` to the `:value` of a `citena.result` expression
  via `citena.result/bind`, short-circuiting left-to-right on the first error
  while preserving type-hint metadata on binding symbols. Interleaved
  `:let [...]` clauses introduce pure local bindings."
  [bindings & body]
  (when-not (and (vector? bindings) (even? (count bindings)))
    (throw (IllegalArgumentException. "let-ok requires an even-length binding vector")))
  (if (empty? bindings)
    `(do ~@body)
    (let [[lhs rhs & more] bindings]
      (if (= :let lhs)
        `(let ~rhs
           (let-ok ~(vec more) ~@body))
        `(bind ~rhs
               (fn [~lhs]
                 (let-ok ~(vec more) ~@body)))))))

(defn collect
  "Combines a sequence of results into one result holding a vector of values,
  or accumulates every error from failing results."
  [results]
  (let [rs (vec results)
        failing (filter err? rs)]
    (if (seq failing)
      (errors (into [] (mapcat :errors) failing))
      (ok (mapv :value rs)))))

(defn map-error-path
  "Prepends `prefix` segments to every error `:path` on a failed result."
  [result prefix]
  (if (err? result)
    (let [prefix-vec (vec prefix)]
      (errors (mapv #(update % :path (fn [p] (into prefix-vec p))) (:errors result))))
    result))

(defn errors-at
  "Returns the vector of structured errors from `result` with `path` prepended
  to each error `:path`, or `[]` when `result` succeeded."
  [result path]
  (if (err? result)
    (:errors (map-error-path result path))
    []))

(defn unwrap-or
  "Returns `:value` on success or `fallback` on failure."
  [result fallback]
  (if (ok? result)
    (:value result)
    fallback))
