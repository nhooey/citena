(ns citena.graph.query
  "Internal delegation facade over `citena.epistemic.query`."
  (:require
   [citena.epistemic.query :as query]))

(defn trace-entry->target-id
  "Delegates to `citena.epistemic.query/trace-entry->target-id`."
  [entry]
  (query/trace-entry->target-id entry))

(defn normalize-trace-edge
  "Delegates to `citena.epistemic.query/normalize-trace-edge`."
  [from-id entry]
  (query/normalize-trace-edge from-id entry))

(defn node-trace-edges
  "Delegates to `citena.epistemic.query/node-trace-edges`."
  [node-id node]
  (query/node-trace-edges node-id node))

(defn node-trace-targets
  "Delegates to `citena.epistemic.query/node-trace-targets`."
  [node]
  (query/node-trace-targets node))

(defn ground-closure
  "Delegates to `citena.epistemic.query/ground-closure`."
  ([graph]
   (query/ground-closure graph))
  ([graph opts]
   (query/ground-closure graph opts)))

(defn node-ground-closure
  "Delegates to `citena.epistemic.query/node-ground-closure`."
  ([graph node-id]
   (query/node-ground-closure graph node-id))
  ([graph node-id opts]
   (query/node-ground-closure graph node-id opts)))

(defn reasoning-breadcrumbs
  "Delegates to `citena.epistemic.query/reasoning-breadcrumbs`."
  ([graph node-id]
   (query/reasoning-breadcrumbs graph node-id))
  ([graph node-id opts]
   (query/reasoning-breadcrumbs graph node-id opts)))

(defn author-clusters
  "Delegates to `citena.epistemic.query/author-clusters`."
  ([indexed-graph]
   (query/author-clusters indexed-graph))
  ([indexed-graph opts]
   (query/author-clusters indexed-graph opts)))

(defn first-party-frontier
  "Delegates to `citena.epistemic.query/first-party-frontier`."
  ([indexed-graph]
   (query/first-party-frontier indexed-graph))
  ([indexed-graph opts]
   (query/first-party-frontier indexed-graph opts)))

(defn blast-radius
  "Delegates to `citena.epistemic.query/blast-radius`."
  ([indexed-graph target-id]
   (query/blast-radius indexed-graph target-id))
  ([indexed-graph target-id opts]
   (query/blast-radius indexed-graph target-id opts)))

(defn claim-source-pairs
  "Delegates to `citena.epistemic.query/claim-source-pairs`."
  ([indexed-graph]
   (query/claim-source-pairs indexed-graph))
  ([indexed-graph opts]
   (query/claim-source-pairs indexed-graph opts))
  ([indexed-graph overlay-citation-fn opts]
   (query/claim-source-pairs indexed-graph overlay-citation-fn opts)))

(defn unused-witnesses
  "Delegates to `citena.epistemic.query/unused-witnesses`."
  ([indexed-graph]
   (query/unused-witnesses indexed-graph))
  ([indexed-graph opts]
   (query/unused-witnesses indexed-graph opts)))
