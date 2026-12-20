(ns citena.html
  "Pure offline HTML5 DOM-subset container resolver, standard CSS selector subset
  validator (`org.htmlunit/htmlunit-cssparser` AST allowlist), cloned-subtree
  widget pruner, and normative HTML plain-text walker backed by `org.jsoup/jsoup`.

  Never performs network I/O (`Jsoup/connect` is never called) and enforces
  `limits.max_file_bytes` and `limits.max_ast_nodes` from shipped defaults."
  (:require
   [citena.defaults :as defaults]
   [citena.markdown :as markdown]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [clojure.string :as string])
  (:import
   (java.io IOException)
   (java.nio.charset StandardCharsets)
   (java.util ArrayList)
   (org.htmlunit.cssparser.parser CSSErrorHandler CSSException CSSOMParser)
   (org.htmlunit.cssparser.parser.condition Condition Condition$ConditionType
                                            NotPseudoClassCondition
                                            NthPseudoClassCondition NthPseudoClassCondition$NthType)
   (org.htmlunit.cssparser.parser.selector ChildSelector DescendantSelector
                                           DirectAdjacentSelector ElementSelector
                                           GeneralAdjacentSelector Selector
                                           Selector$SelectorType SelectorList)
   (org.jsoup Jsoup)
   (org.jsoup.nodes Comment DataNode Document DocumentType Element Node TextNode XmlDeclaration)
   (org.jsoup.parser Parser)
   (org.jsoup.select Evaluator QueryParser Selector$SelectorParseException)))

(def non-content-tags
  "HTML element tags always stripped alongside HTML comments before plain-text
  extraction."
  #{"script" "style" "noscript" "template"})

(def transparent-wrapper-tags
  "Structural wrapper tags that flatten child blocks seamlessly so wrapper
  refactors produce zero byte change."
  #{"div" "section" "article" "main" "header" "footer" "aside" "nav"
    "figure" "details" "dl" "body" "html"})

(def leaf-block-tags
  "Block elements separated by `\"\\n\\n\"` whose boundaries trim leading and
  trailing ASCII whitespace."
  #{"p" "h1" "h2" "h3" "h4" "h5" "h6" "figcaption" "dt" "dd" "summary" "caption"})

(def list-tags
  "List container tags whose `<li>` items join with `\"\\n\"`."
  #{"ul" "ol"})

(def inline-tags
  "Inline formatting and semantic tags flattened via direct child concatenation."
  #{"span" "a" "strong" "b" "em" "i" "code" "mark" "del" "ins" "sub" "sup"
    "small" "kbd" "samp" "var" "abbr" "cite" "q" "time" "s" "u" "data" "dfn"
    "bdi" "bdo" "ruby" "rt" "rp" "label" "output"})

(def ^:private void-empty-tags
  #{"hr" "img" "svg" "canvas" "iframe" "object" "embed" "video" "audio"
    "source" "track" "area" "base" "col" "colgroup" "link" "meta" "param"
    "wbr" "input"})

(def ^:private simple-structural-pseudos
  #{"root" "empty"
    "first-child" "last-child" "only-child"
    "first-of-type" "last-of-type" "only-of-type"})

(def ^:private allowed-nth-types
  #{NthPseudoClassCondition$NthType/NTH_CHILD
    NthPseudoClassCondition$NthType/NTH_LAST_CHILD
    NthPseudoClassCondition$NthType/NTH_OF_TYPE
    NthPseudoClassCondition$NthType/NTH_LAST_OF_TYPE})

;; Condition types with identical semantics across jsoup and Rust scraper.
;; Intentionally omits ONE_OF_ATTRIBUTE_CONDITION (`~=`) because jsoup
;; interprets `[attr~=regex]` as a Java regex matcher rather than CSS
;; whitespace-separated word matching, and rejects `:is`, `:where`, `:has`,
;; `:lang`, and pseudo-elements.
(def ^:private allowed-simple-condition-types
  #{Condition$ConditionType/ID_CONDITION
    Condition$ConditionType/CLASS_CONDITION
    Condition$ConditionType/ATTRIBUTE_CONDITION
    Condition$ConditionType/PREFIX_ATTRIBUTE_CONDITION
    Condition$ConditionType/SUFFIX_ATTRIBUTE_CONDITION
    Condition$ConditionType/SUBSTRING_ATTRIBUTE_CONDITION
    Condition$ConditionType/BEGIN_HYPHEN_ATTRIBUTE_CONDITION})

(declare allowed-selector?)

(defn- allowed-condition?
  [^Condition cond-node in-not?]
  (let [ctype (.getConditionType cond-node)]
    (cond
      (contains? allowed-simple-condition-types ctype)
      true

      (= ctype Condition$ConditionType/PSEUDO_CLASS_CONDITION)
      (when-let [v (.getValue cond-node)]
        (contains? simple-structural-pseudos (string/lower-case v)))

      (= ctype Condition$ConditionType/NTH_PSEUDO_CLASS_CONDITION)
      (let [^NthPseudoClassCondition nth-cond cond-node]
        (and (contains? allowed-nth-types (.getType nth-cond))
             (nil? (.getSelectors nth-cond))))

      (= ctype Condition$ConditionType/NOT_PSEUDO_CLASS_CONDITION)
      (let [^NotPseudoClassCondition not-cond cond-node
            inner (.getSelectors not-cond)]
        (and (not in-not?)
             (some? inner)
             (pos? (.size inner))
             (every? #(allowed-selector? % true) inner)))

      :else false)))

(defn- allowed-selector?
  [^Selector sel in-not?]
  (when (some? sel)
    (let [stype (.getSelectorType sel)]
      (cond
        (= stype Selector$SelectorType/ELEMENT_NODE_SELECTOR)
        (let [^ElementSelector el-sel sel
              local-name (.getLocalName el-sel)]
          (and (or (nil? local-name) (not (string/includes? local-name "|")))
               (every? #(allowed-condition? % in-not?) (.getConditions el-sel))))

        (= stype Selector$SelectorType/DESCENDANT_SELECTOR)
        (let [^DescendantSelector ds sel]
          (and (allowed-selector? (.getAncestorSelector ds) in-not?)
               (allowed-selector? (.getSimpleSelector ds) in-not?)))

        (= stype Selector$SelectorType/CHILD_SELECTOR)
        (let [^ChildSelector cs sel]
          (and (allowed-selector? (.getAncestorSelector cs) in-not?)
               (allowed-selector? (.getSimpleSelector cs) in-not?)))

        (= stype Selector$SelectorType/DIRECT_ADJACENT_SELECTOR)
        (let [^DirectAdjacentSelector das sel]
          (and (allowed-selector? (.getSelector das) in-not?)
               (allowed-selector? (.getSimpleSelector das) in-not?)))

        (= stype Selector$SelectorType/GENERAL_ADJACENT_SELECTOR)
        (let [^GeneralAdjacentSelector gas sel]
          (and (allowed-selector? (.getSelector gas) in-not?)
               (allowed-selector? (.getSimpleSelector gas) in-not?)))

        :else false))))

(defn- parse-css-selector-list
  ^SelectorList [^String trimmed]
  (let [parse-error (atom nil)
        parser (doto (CSSOMParser.)
                 (.setErrorHandler
                  (reify CSSErrorHandler
                    (warning [_ ex]
                      (swap! parse-error #(or % (.getMessage ex)))
                      (throw ex))
                    (error [_ ex]
                      (swap! parse-error #(or % (.getMessage ex)))
                      (throw ex))
                    (fatalError [_ ex]
                      (swap! parse-error #(or % (.getMessage ex)))
                      (throw ex)))))]
    (try
      (let [^SelectorList sels (.parseSelectors parser trimmed)]
        (when (and (nil? @parse-error)
                   (some? sels)
                   (pos? (.size sels)))
          sels))
      (catch CSSException _ nil)
      (catch IOException _ nil))))

(defn validate-css-selector
  "Validates `selector` strictly against the deterministic standard CSS
  selector subset shared between `org.jsoup/jsoup` and Rust `scraper`,
  parsing with `org.htmlunit/htmlunit-cssparser` and walking the AST against
  a fail-closed allowlist that rejects `jsoup`-proprietary and regex
  pseudo-selectors (`:contains`, `:matches`, `:has`, `:lt`, `:gt`, `:eq`,
  `[attr~=...]`, `!=`, `[^...]`), pseudo-elements, nested `:not(...)`, and
  malformed syntax with `:anchor/invalid-container`.

  Returns `{:ok true :value {:selector trimmed :evaluator Evaluator}}`."
  ([selector]
   (validate-css-selector selector [:container :selector]))
  ([selector error-path]
   (if-not (and (string? selector) (not (string/blank? selector)))
     (result/err :anchor/invalid-container
                 "HTML container CSS selector must be a non-empty string"
                 error-path)
     (let [trimmed (string/trim selector)
           parsed (parse-css-selector-list trimmed)]
       (if-not (and (some? parsed)
                    (every? #(allowed-selector? % false) parsed))
         (result/err :anchor/invalid-container
                     (str "Unsupported or malformed CSS selector (only deterministic standard CSS subset is allowed): "
                          (pr-str selector))
                     error-path)
         (try
           (let [^Evaluator evaluator (QueryParser/parse trimmed)]
             (result/ok {:selector trimmed
                         :evaluator evaluator}))
           (catch Selector$SelectorParseException ex
             (result/err :anchor/invalid-container
                         (str "Invalid CSS selector " (pr-str selector) ": " (.getMessage ex))
                         error-path))
           (catch IllegalArgumentException ex
             (result/err :anchor/invalid-container
                         (str "Invalid CSS selector " (pr-str selector) ": " (.getMessage ex))
                         error-path))))))))

(defn- count-dom-nodes
  [^Node root]
  (loop [stack [root]
         total 0]
    (if-let [^Node node (peek stack)]
      (let [children (.childNodes node)]
        (recur (into (pop stack) children) (inc total)))
      total)))

(defn- parse-html-document
  [doc-input {:keys [max-file-bytes max-ast-nodes]}]
  (let [lims (defaults/section :limits)
        byte-limit (if (some? max-file-bytes) max-file-bytes (:max_file_bytes lims))
        node-limit (if (some? max-ast-nodes) max-ast-nodes (:max_ast_nodes lims))]
    (result/bind
     (markdown/->utf8-bytes doc-input)
     (fn [^bytes raw-bytes]
       (result/bind
        (markdown/decode-utf8 raw-bytes {:max-file-bytes byte-limit})
        (fn [^String html-str]
          (let [parser (doto (Parser/htmlParser)
                         (.setTrackPosition true))
                ^Document doc (Jsoup/parse html-str "" parser)
                node-count (count-dom-nodes doc)]
            (if (and (some? node-limit) (> node-count (long node-limit)))
              (result/err :html/ast-too-large
                          (str "Parsed HTML DOM exceeds max_ast_nodes limit of " node-limit)
                          [:container])
              (result/ok {:raw-bytes raw-bytes
                          :html html-str
                          :doc doc
                          :byte-table (utf8/utf16->utf8-table html-str)})))))))))

(defn parse-document
  "Parses UTF-8 HTML5 `doc-input` offline and in-memory via `org.jsoup/jsoup`,
  enforcing `limits.max_file_bytes` and `limits.max_ast_nodes` with zero
  network I/O.

  The returned `{:raw-bytes :html :doc :byte-table}` map is immutable across
  `resolve-container-from-doc` calls (which clone matched elements before
  pruning) and safe to cache per evaluation run."
  ([doc-input]
   (parse-document doc-input {}))
  ([doc-input opts]
   (parse-html-document doc-input opts)))

(defn- element-byte-bounds
  [^Element el ^ints byte-table ^bytes raw-bytes]
  (let [start-r (.sourceRange el)
        end-r (.endSourceRange el)
        max-u16 (dec (alength byte-table))
        total-bytes (alength raw-bytes)]
    (if (and (.isTracked start-r) (<= 0 (.startPos start-r) max-u16))
      (let [b-start (aget byte-table (.startPos start-r))
            u16-end (cond
                      (and (.isTracked end-r) (<= (.startPos start-r) (.endPos end-r) max-u16))
                      (.endPos end-r)

                      (<= (.startPos start-r) (.endPos start-r) max-u16)
                      (.endPos start-r)

                      :else max-u16)
            b-end (aget byte-table u16-end)]
        [b-start (max b-start b-end)])
      [0 total-bytes])))

(defn- ascii-ws?
  [^Character ch]
  (let [c (int ch)]
    (or (== c 0x20) (== c 0x09) (== c 0x0A) (== c 0x0C) (== c 0x0D))))

(defn- trim-ascii
  [^String s]
  (let [n (.length s)]
    (loop [start 0]
      (if (and (< start n) (ascii-ws? (.charAt s start)))
        (recur (inc start))
        (loop [end n]
          (if (and (> end start) (ascii-ws? (.charAt s (dec end))))
            (recur (dec end))
            (subs s start end)))))))

(defn- normalize-newlines
  [^String s]
  (-> s
      (string/replace "\r\n" "\n")
      (string/replace "\r" "\n")))

(defn- strip-one-trailing-newline
  [^String s]
  (if (and (pos? (.length s)) (= \newline (.charAt s (dec (.length s)))))
    (subs s 0 (dec (.length s)))
    s))

(defn- render-pre-text
  [^Element pre-el]
  (let [sb (StringBuilder.)]
    (letfn [(walk-pre [^Node node]
              (cond
                (instance? TextNode node)
                (.append sb (.getWholeText ^TextNode node))

                (instance? Element node)
                (let [^Element el node
                      tag (.normalName el)]
                  (cond
                    (contains? non-content-tags tag) nil
                    (= "br" tag) (.append sb \newline)
                    :else (doseq [^Node child (.childNodes el)]
                            (walk-pre child))))

                :else nil))]
      (doseq [^Node child (.childNodes pre-el)]
        (walk-pre child))
      (strip-one-trailing-newline (normalize-newlines (.toString sb))))))

(defn- contains-block-element?
  [^Element el]
  (boolean
   (some (fn [^Node child]
           (when (instance? Element child)
             (let [tag (.normalName ^Element child)]
               (or (contains? transparent-wrapper-tags tag)
                   (contains? leaf-block-tags tag)
                   (contains? list-tags tag)
                   (contains? #{"pre" "blockquote" "table" "tr" "li"} tag)
                   (and (not (contains? non-content-tags tag))
                        (not (contains? inline-tags tag))
                        (not (contains? void-empty-tags tag))
                        (not= "br" tag)
                        (contains-block-element? ^Element child))))))
         (.childNodes el))))

(defn- render-inline-node
  [^StringBuilder sb ^Node node]
  (cond
    (instance? TextNode node)
    (.append sb (normalize-newlines (.getWholeText ^TextNode node)))

    (or (instance? Comment node)
        (instance? DocumentType node)
        (instance? XmlDeclaration node)
        (instance? DataNode node))
    nil

    (instance? Element node)
    (let [^Element el node
          tag (.normalName el)]
      (cond
        (contains? non-content-tags tag) nil
        (contains? void-empty-tags tag) nil
        (= "br" tag) (.append sb \newline)
        :else
        (doseq [^Node child (.childNodes el)]
          (render-inline-node sb child))))

    :else nil))

(declare collect-blocks-from-nodes)

(defn- render-block-children
  [^Element el]
  (let [blocks (collect-blocks-from-nodes (.childNodes el))]
    (string/join "\n\n" blocks)))

(defn- render-table-row
  [^Element tr-el]
  (let [cells (into []
                    (keep (fn [^Node child]
                            (when (and (instance? Element child)
                                       (contains? #{"td" "th"} (.normalName ^Element child)))
                              (trim-ascii (render-block-children ^Element child)))))
                    (.childNodes tr-el))]
    (when (seq cells)
      (string/join " | " cells))))

(defn- collect-table-rows
  [^Element table-el]
  (let [rows (ArrayList.)]
    (doseq [^Node child (.childNodes table-el)]
      (when (instance? Element child)
        (let [^Element cel child
              tag (.normalName cel)]
          (cond
            (= "tr" tag)
            (when-let [row-str (render-table-row cel)]
              (when-not (empty? row-str)
                (.add rows row-str)))

            (contains? #{"thead" "tbody" "tfoot"} tag)
            (doseq [^Node sub (.childNodes cel)]
              (when (and (instance? Element sub) (= "tr" (.normalName ^Element sub)))
                (when-let [row-str (render-table-row ^Element sub)]
                  (when-not (empty? row-str)
                    (.add rows row-str)))))

            :else nil))))
    (vec rows)))

(defn- render-list-element
  [^Element list-el]
  (let [items (ArrayList.)]
    (doseq [^Node child (.childNodes list-el)]
      (when (instance? Element child)
        (let [^Element cel child
              tag (.normalName cel)]
          (cond
            (= "li" tag)
            (let [item-str (render-block-children cel)]
              (when-not (empty? item-str)
                (.add items item-str)))

            (contains? non-content-tags tag) nil

            :else
            (doseq [b (collect-blocks-from-nodes [cel])]
              (.add items b))))))
    (string/join "\n" items)))

(defn- collect-blocks-from-nodes
  [nodes]
  (let [blocks (ArrayList.)
        inline-buf (StringBuilder.)
        flush-inline! (fn []
                        (when (pos? (.length inline-buf))
                          (let [trimmed (trim-ascii (.toString inline-buf))]
                            (.setLength inline-buf 0)
                            (when-not (empty? trimmed)
                              (.add blocks trimmed)))))]
    (doseq [^Node node nodes]
      (cond
        (or (instance? Comment node)
            (instance? DocumentType node)
            (instance? XmlDeclaration node)
            (instance? DataNode node))
        nil

        (instance? TextNode node)
        (.append inline-buf (normalize-newlines (.getWholeText ^TextNode node)))

        (instance? Element node)
        (let [^Element el node
              tag (.normalName el)]
          (cond
            (contains? non-content-tags tag)
            nil

            (contains? void-empty-tags tag)
            nil

            (= "br" tag)
            (.append inline-buf \newline)

            (contains? inline-tags tag)
            (render-inline-node inline-buf el)

            (contains? transparent-wrapper-tags tag)
            (do
              (flush-inline!)
              (doseq [b (collect-blocks-from-nodes (.childNodes el))]
                (.add blocks b)))

            (= "pre" tag)
            (do
              (flush-inline!)
              (let [pre-str (render-pre-text el)]
                (when-not (empty? pre-str)
                  (.add blocks pre-str))))

            (contains? list-tags tag)
            (do
              (flush-inline!)
              (let [list-str (render-list-element el)]
                (when-not (empty? list-str)
                  (.add blocks list-str))))

            (= "table" tag)
            (do
              (flush-inline!)
              (doseq [^Node child (.childNodes el)]
                (when (and (instance? Element child) (= "caption" (.normalName ^Element child)))
                  (let [cap (trim-ascii (render-block-children ^Element child))]
                    (when-not (empty? cap)
                      (.add blocks cap)))))
              (let [rows (collect-table-rows el)]
                (when (seq rows)
                  (.add blocks (string/join "\n" rows)))))

            (contains? #{"thead" "tbody" "tfoot"} tag)
            (do
              (flush-inline!)
              (let [rows (collect-table-rows el)]
                (when (seq rows)
                  (.add blocks (string/join "\n" rows)))))

            (= "tr" tag)
            (do
              (flush-inline!)
              (when-let [row-str (render-table-row el)]
                (when-not (empty? row-str)
                  (.add blocks row-str))))

            (contains? #{"blockquote" "li" "td" "th"} tag)
            (do
              (flush-inline!)
              (let [inner (render-block-children el)]
                (when-not (empty? inner)
                  (.add blocks inner))))

            (contains? leaf-block-tags tag)
            (do
              (flush-inline!)
              (let [inner (trim-ascii (render-block-children el))]
                (when-not (empty? inner)
                  (.add blocks inner))))

            (contains-block-element? el)
            (do
              (flush-inline!)
              (doseq [b (collect-blocks-from-nodes (.childNodes el))]
                (.add blocks b)))

            :else
            (render-inline-node inline-buf el)))

        :else nil))
    (flush-inline!)
    (vec blocks)))

(defn render-element-plain-text
  "Walks a pruned `jsoup` `Element` using the normative HTML plain-text walker,
  returning the unnormalized stripped `rendered_text` kernel string."
  [^Element el]
  (string/join "\n\n" (collect-blocks-from-nodes [el])))

(defn- collect-comments-and-non-content
  "Collects all non-content descendant elements (`<script>`, `<style>`,
  `<noscript>`, `<template>`) and HTML comment nodes strictly inside `root`."
  [^Element root]
  (let [to-remove (ArrayList.)]
    (loop [stack (vec (.childNodes root))]
      (if-let [^Node node (peek stack)]
        (let [rest-stack (pop stack)]
          (cond
            (or (instance? Comment node)
                (instance? XmlDeclaration node)
                (instance? DocumentType node))
            (do
              (.add to-remove node)
              (recur rest-stack))

            (instance? Element node)
            (if (contains? non-content-tags (.normalName ^Element node))
              (do
                (.add to-remove node)
                (recur rest-stack))
              (recur (into rest-stack (.childNodes node))))

            :else
            (recur rest-stack)))
        to-remove))))

(defn- prune-and-extract
  "Clones `selected-el`, checks that no `exclude` selector matches the selected
  root itself, collects all default non-content nodes and `exclude`-matched
  descendants against the intact cloned subtree before detaching
  (order-independent across sibling selectors), and runs the normative HTML
  plain-text walker."
  [^Element selected-el exclude-specs]
  (let [^Element cloned (.clone selected-el)
        root-hit (some (fn [{:keys [selector ^Evaluator evaluator]}]
                         (when (.is cloned evaluator)
                           selector))
                       exclude-specs)]
    (if (some? root-hit)
      (result/err :anchor/invalid-container
                  (str "HTML exclude selector matched the selected container root element itself: "
                       (pr-str root-hit))
                  [:container :exclude])
      (let [default-removals (collect-comments-and-non-content cloned)
            ;; Collect all exclude matches against the intact cloned subtree
            ;; before detaching anything so sibling selector order cannot matter.
            exclude-results (mapv (fn [{:keys [selector ^Evaluator evaluator]}]
                                    (let [matched (.select cloned evaluator)]
                                      {:selector selector
                                       :matches (.size matched)
                                       :elements matched}))
                                  exclude-specs)]
        (doseq [^Node n default-removals]
          (when (.hasParent n)
            (.remove n)))
        (doseq [{:keys [elements]} exclude-results
                ^Element el elements]
          (when (.hasParent el)
            (.remove el)))
        (let [rendered (render-element-plain-text cloned)
              exclude-counts (mapv #(select-keys % [:selector :matches]) exclude-results)]
          (if (string/blank? rendered)
            (result/err :anchor/invalid-container
                        "Pruned HTML container produced an empty or whitespace-only text kernel"
                        [:container])
            (result/ok {:rendered-text rendered
                        :exclude-counts exclude-counts})))))))

(defn validate-container-spec
  "Validates an `:html_element` container specification map, checking `:kind`,
  `:selector`, optional `:exclude`, optional `:occurrence`, and optional
  `:inherit_exclude` against the deterministic standard CSS selector subset."
  [{:keys [kind selector exclude occurrence inherit_exclude] :as spec}]
  (cond
    (not (map? spec))
    (result/err :anchor/invalid-container "HTML container specification must be a map" [:container])

    (and (some? kind) (not= :html_element kind))
    (result/err :anchor/unsupported-container
                (str "Expected :html_element container kind, got " (pr-str kind))
                [:container :kind])

    (and (some? occurrence) (not (and (integer? occurrence) (pos? occurrence))))
    (result/err :anchor/invalid-container
                "HTML container :occurrence must be a 1-based positive integer"
                [:container :occurrence])

    (and (contains? spec :inherit_exclude)
         (some? inherit_exclude)
         (not (boolean? inherit_exclude)))
    (result/err :anchor/invalid-container
                "HTML container :inherit_exclude must be a boolean"
                [:container :inherit_exclude])

    (and (some? exclude) (or (not (vector? exclude)) (empty? exclude)))
    (result/err :anchor/invalid-container
                "HTML container :exclude must be a non-empty vector of CSS selectors"
                [:container :exclude])

    :else
    (result/bind
     (validate-css-selector selector [:container :selector])
     (fn [sel-spec]
       (result/map-ok
        (result/collect
         (map-indexed (fn [idx ex-sel]
                        (validate-css-selector ex-sel [:container :exclude idx]))
                      (or exclude [])))
        (fn [exclude-specs]
          {:selector-spec sel-spec
           :exclude-specs exclude-specs
           :occurrence occurrence
           :inherit-exclude inherit_exclude}))))))

(defn- canonical-address
  [selector exclude explicit-occurrence match-count inherit-exclude]
  (cond-> {:kind :html_element
           :selector selector}
    (seq exclude) (assoc :exclude (vec exclude))
    (false? inherit-exclude) (assoc :inherit_exclude false)
    (or (some? explicit-occurrence) (> match-count 1))
    (assoc :occurrence (or explicit-occurrence 1))))

(defn- build-container-node
  [selector exclude resolved-occurrence explicit-occurrence match-count inherit-exclude
   byte-start byte-end rendered-text exclude-counts]
  (let [raw-kernel-bytes (.getBytes ^String rendered-text StandardCharsets/UTF_8)]
    {:kind :html_element
     :address (canonical-address selector exclude explicit-occurrence match-count inherit-exclude)
     :selector selector
     :exclude (vec (or exclude []))
     :occurrence resolved-occurrence
     :match-count match-count
     :exclude-counts exclude-counts
     :byte-start byte-start
     :byte-end byte-end
     :raw-bytes raw-kernel-bytes
     :text rendered-text
     :rendered-text rendered-text}))

(defn inspect-containers
  "Parses `doc-input` offline as HTML5, validates `selector` and `exclude`
  against the standard CSS subset, and inspects every matched element
  occurrence with per-selector `exclude` match counts and stripped minimal
  `rendered_text` kernels."
  ([doc-input container-spec]
   (inspect-containers doc-input container-spec {}))
  ([doc-input container-spec opts]
   (result/bind
    (validate-container-spec container-spec)
    (fn [{:keys [selector-spec exclude-specs inherit-exclude]}]
      (result/bind
       (parse-html-document doc-input opts)
       (fn [{:keys [^Document doc ^ints byte-table ^bytes raw-bytes]}]
         (let [^Evaluator sel-eval (:evaluator selector-spec)
               sel-str (:selector selector-spec)
               excl-strs (mapv :selector exclude-specs)
               matches (.select doc sel-eval)
               total (.size matches)
               occurrences
               (mapv (fn [zero-idx]
                       (let [^Element el (.get matches (int zero-idx))
                             occ (inc zero-idx)
                             [b-start b-end] (element-byte-bounds el byte-table raw-bytes)
                             pruned (prune-and-extract el exclude-specs)]
                         (if (result/ok? pruned)
                           (let [{:keys [rendered-text exclude-counts]} (:value pruned)]
                             (assoc (build-container-node sel-str excl-strs occ (when (> total 1) occ) total
                                                          inherit-exclude
                                                          b-start b-end rendered-text exclude-counts)
                                    :valid? true))
                           {:kind :html_element
                            :address (canonical-address sel-str excl-strs (when (> total 1) occ) total inherit-exclude)
                            :selector sel-str
                            :exclude excl-strs
                            :occurrence occ
                            :match-count total
                            :byte-start b-start
                            :byte-end b-end
                            :valid? false
                            :error (first (:errors pruned))})))
                     (range total))]
           (result/ok {:selector sel-str
                       :exclude excl-strs
                       :match-count total
                       :occurrences occurrences}))))))))

(defn- resolve-validated-container-from-doc
  [{:keys [^Document doc ^ints byte-table ^bytes raw-bytes]}
   {:keys [selector-spec exclude-specs occurrence inherit-exclude]}]
  (let [^Evaluator sel-eval (:evaluator selector-spec)
        sel-str (:selector selector-spec)
        excl-strs (mapv :selector exclude-specs)
        matches (.select doc sel-eval)
        total (.size matches)]
    (cond
      (zero? total)
      (result/err :anchor/missing-container
                  (str "HTML selector matched 0 elements: " (pr-str sel-str))
                  [:container :selector])

      (some? occurrence)
      (if (<= 1 occurrence total)
        (let [^Element el (.get matches (int (dec occurrence)))
              [b-start b-end] (element-byte-bounds el byte-table raw-bytes)]
          (result/map-ok
           (prune-and-extract el exclude-specs)
           (fn [{:keys [rendered-text exclude-counts]}]
             (build-container-node sel-str excl-strs occurrence occurrence total
                                   inherit-exclude
                                   b-start b-end rendered-text exclude-counts))))
        (result/err :anchor/missing-container
                    (str "HTML container occurrence " occurrence " out of range (found " total ")")
                    [:container :occurrence]))

      (> total 1)
      (let [candidates
            (mapv (fn [zero-idx]
                    (let [^Element el (.get matches (int zero-idx))
                          occ (inc zero-idx)
                          [b-start b-end] (element-byte-bounds el byte-table raw-bytes)
                          pruned (prune-and-extract el exclude-specs)
                          preview (when (result/ok? pruned)
                                    (utf8/surrogate-safe-preview (:rendered-text (:value pruned)) 120))]
                      (cond-> {:occurrence occ
                               :byte_start b-start
                               :byte_end b-end}
                        (some? preview) (assoc :preview preview))))
                  (range total))]
        (result/errors
         [(assoc (result/error :anchor/ambiguous-container
                               (str "HTML selector matched " total
                                    " elements without :occurrence: " (pr-str sel-str))
                               [:container])
                 :candidates candidates)]))

      :else
      (let [^Element el (.get matches 0)
            [b-start b-end] (element-byte-bounds el byte-table raw-bytes)]
        (result/map-ok
         (prune-and-extract el exclude-specs)
         (fn [{:keys [rendered-text exclude-counts]}]
           (build-container-node sel-str excl-strs 1 nil total
                                 inherit-exclude
                                 b-start b-end rendered-text exclude-counts)))))))

(defn resolve-container-from-doc
  "Resolves a single unambiguous `:html_element` container from an already-parsed
  `parsed-doc` map returned by `parse-document`, cloning matched elements before
  pruning so the parsed DOM remains immutable across repeated lookups."
  [parsed-doc container-spec]
  (result/bind
   (validate-container-spec container-spec)
   #(resolve-validated-container-from-doc parsed-doc %)))

(defn resolve-container
  "Resolves a single unambiguous `:html_element` container from UTF-8 HTML5
  `doc-input`, pruning non-content tags, comments, and `exclude` descendants on
  a cloned subtree and returning a canonical container node whose `:raw-bytes`,
  `:text`, and `:rendered-text` all carry the unnormalized stripped minimal
  `rendered_text` kernel."
  ([doc-input container-spec]
   (resolve-container doc-input container-spec {}))
  ([doc-input container-spec opts]
   (result/bind
    (validate-container-spec container-spec)
    (fn [validated]
      (result/bind
       (parse-html-document doc-input opts)
       #(resolve-validated-container-from-doc % validated))))))

(defn render-document-text-from-doc
  "Strips non-content tags and HTML comments from a cloned `body` (or root
  document) of an already-parsed `parsed-doc` map and renders stripped plain
  text via the normative HTML plain-text walker."
  [{:keys [^Document doc]}]
  (let [^Element root (or (.body doc) doc)
        ^Element cloned (.clone root)]
    (doseq [^Node n (collect-comments-and-non-content cloned)]
      (when (.hasParent n)
        (.remove n)))
    (render-element-plain-text cloned)))

(defn render-document-text
  "Parses UTF-8 HTML5 `doc-input` offline, strips non-content tags and HTML
  comments from a cloned `body` (or root document), and renders stripped plain
  text via the normative HTML plain-text walker."
  ([doc-input]
   (render-document-text doc-input {}))
  ([doc-input opts]
   (result/map-ok
    (parse-html-document doc-input opts)
    render-document-text-from-doc)))
