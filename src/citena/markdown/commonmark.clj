(ns citena.markdown.commonmark
  "JVM Markdown AST adapter over `org.commonmark/commonmark` (>= 0.24.0) with
  GFM tables and strikethrough extensions and `IncludeSourceSpans/BLOCKS_AND_INLINES`.

  Translates UTF-16 `SourceSpan.getInputIndex()` offsets through a single
  per-document UTF-16-to-UTF-8 byte table, enforces canonical trimmed container
  slices, strips outer quote/list prefixes symmetrically across inner lines,
  and renders plain text via an explicit normative AST walker."
  (:require
   [citena.defaults :as defaults]
   [citena.markdown :as markdown]
   [citena.result :as result]
   [citena.utf8 :as utf8]
   [clojure.string :as string]
   [medley.core :as medley])
  (:import
   (java.nio.charset StandardCharsets)
   (org.commonmark.ext.gfm.strikethrough Strikethrough StrikethroughExtension)
   (org.commonmark.ext.gfm.tables TableBlock TableBody TableCell TableHead TableRow TablesExtension)
   (org.commonmark.node BlockQuote BulletList Code Document Emphasis FencedCodeBlock
                        HardLineBreak Heading HtmlBlock HtmlInline Image
                        IndentedCodeBlock ListItem Link Node OrderedList
                        Paragraph SoftLineBreak StrongEmphasis Text ThematicBreak)
   (org.commonmark.parser IncludeSourceSpans Parser)))

(defn- build-parser
  ^Parser []
  (-> (Parser/builder)
      (.extensions [(TablesExtension/create)
                    (StrikethroughExtension/create)])
      (.includeSourceSpans IncludeSourceSpans/BLOCKS_AND_INLINES)
      (.build)))

(def ^:private default-parser-instance
  (delay (build-parser)))

(defn- split-lines
  "Splits `text` on CRLF, LF, or standalone CR, keeping exact byte offsets and
  original line ending strings."
  [^String text ^ints byte-table]
  (let [n (.length text)]
    (loop [i 0
           line-start 0
           lines []]
      (if (>= i n)
        (if (or (empty? lines) (< line-start n))
          (conj lines {:text (subs text line-start n)
                       :eol ""
                       :byte-start (aget byte-table line-start)
                       :byte-end (aget byte-table n)
                       :raw-byte-end (aget byte-table n)})
          lines)
        (let [ch (.charAt text i)]
          (cond
            (= ch \return)
            (let [crlf? (and (< (inc i) n) (= (.charAt text (inc i)) \newline))
                  eol-end (if crlf? (+ i 2) (inc i))
                  eol (if crlf? "\r\n" "\r")]
              (recur eol-end eol-end
                     (conj lines {:text (subs text line-start i)
                                  :eol eol
                                  :byte-start (aget byte-table line-start)
                                  :byte-end (aget byte-table i)
                                  :raw-byte-end (aget byte-table eol-end)})))

            (= ch \newline)
            (recur (inc i) (inc i)
                   (conj lines {:text (subs text line-start i)
                                :eol "\n"
                                :byte-start (aget byte-table line-start)
                                :byte-end (aget byte-table i)
                                :raw-byte-end (aget byte-table (inc i))}))

            :else
            (recur (inc i) line-start lines)))))))

(defn- node-children
  [^Node node]
  (loop [child (.getFirstChild node)
         acc []]
    (if child
      (recur (.getNext child) (conj acc child))
      acc)))

(defn- count-ast-nodes
  [^Node root]
  (loop [stack [root]
         total 0]
    (if-let [node (peek stack)]
      (recur (into (pop stack) (node-children node)) (inc total))
      total)))

(defn- trim-single-trailing-newline
  [^String s]
  (cond
    (string/ends-with? s "\r\n") (subs s 0 (- (count s) 2))
    (or (string/ends-with? s "\n")
        (string/ends-with? s "\r")) (subs s 0 (dec (count s)))
    :else s))

(defn- render-node-plain
  "Normative cross-language AST plain-text walker."
  [^Node node]
  (cond
    (instance? Text node)
    (.getLiteral ^Text node)

    (instance? Code node)
    (.getLiteral ^Code node)

    (instance? SoftLineBreak node)
    " "

    (instance? HardLineBreak node)
    "\n"

    (or (instance? Emphasis node)
        (instance? StrongEmphasis node)
        (instance? Strikethrough node)
        (instance? Link node)
        (instance? Image node)
        (instance? Heading node)
        (instance? Paragraph node)
        (instance? TableCell node))
    (apply str (map render-node-plain (node-children node)))

    (instance? FencedCodeBlock node)
    (trim-single-trailing-newline (or (.getLiteral ^FencedCodeBlock node) ""))

    (instance? IndentedCodeBlock node)
    (trim-single-trailing-newline (or (.getLiteral ^IndentedCodeBlock node) ""))

    (instance? TableRow node)
    (string/join " | " (map render-node-plain (node-children node)))

    (or (instance? TableHead node)
        (instance? TableBody node)
        (instance? TableBlock node)
        (instance? BulletList node)
        (instance? OrderedList node))
    (->> (node-children node)
         (map render-node-plain)
         (remove string/blank?)
         (string/join "\n"))

    (or (instance? Document node)
        (instance? BlockQuote node)
        (instance? ListItem node))
    (->> (node-children node)
         (map render-node-plain)
         (remove empty?)
         (string/join "\n\n"))

    (or (instance? HtmlInline node)
        (instance? HtmlBlock node)
        (instance? ThematicBreak node))
    ""

    :else
    (apply str (map render-node-plain (node-children node)))))

(defn- render-nodes-plain
  [nodes]
  (->> nodes
       (map render-node-plain)
       (remove empty?)
       (string/join "\n\n")))

(defn- first-span-line
  [^Node node]
  (when-let [spans (seq (.getSourceSpans node))]
    (.getLineIndex ^org.commonmark.node.SourceSpan (first spans))))

(defn- node-byte-span
  [^Node node ^ints byte-table]
  (let [spans (.getSourceSpans node)]
    (when (seq spans)
      (let [^org.commonmark.node.SourceSpan first-s (first spans)
            ^org.commonmark.node.SourceSpan last-s (last spans)
            start-u16 (.getInputIndex first-s)
            end-u16 (+ (.getInputIndex last-s) (.getLength last-s))]
        [(aget byte-table start-u16)
         (aget byte-table end-u16)
         (.getLineIndex first-s)
         (.getLineIndex last-s)]))))

(defn- line-range->byte-bounds
  [lines first-line last-line]
  (let [first-entry (nth lines first-line)
        last-entry (nth lines last-line)]
    [(:byte-start first-entry) (:byte-end last-entry)]))

(defn- strip-leading-up-to-spaces
  ([^String s max-spaces]
   (strip-leading-up-to-spaces s max-spaces 0))
  ([^String s max-spaces start-col]
   (let [len (.length s)
         target-col (+ (long start-col) (long max-spaces))]
     (loop [i 0
            cols (long start-col)]
       (if (>= i len)
         (subs s i)
         (let [ch (.charAt s i)]
           (cond
             (and (= ch \space) (< cols target-col))
             (recur (inc i) (inc cols))

             (and (= ch \tab) (< cols target-col))
             (let [tab-step (- 4 (mod cols 4))]
               (if (<= (+ cols tab-step) target-col)
                 (recur (inc i) (+ cols tab-step))
                 ;; Partial tab consumption expands remaining spaces.
                 (str (apply str (repeat (- (+ cols tab-step) target-col) " "))
                      (subs s (inc i)))))

             :else
             (subs s i))))))))

(defn- strip-blockquote-prefix
  [^String line]
  (let [len (.length line)
        idx (loop [i 0
                   spaces 0]
              (if (and (< i len) (< spaces 3) (= (.charAt line i) \space))
                (recur (inc i) (inc spaces))
                i))]
    (if (and (< idx len) (= (.charAt line idx) \>))
      (let [after-gt (inc idx)]
        (cond
          (and (< after-gt len) (= (.charAt line after-gt) \space))
          (subs line (inc after-gt))

          (and (< after-gt len) (= (.charAt line after-gt) \tab))
          (let [rem-spaces (dec (- 4 (mod after-gt 4)))]
            (str (apply str (repeat rem-spaces " "))
                 (subs line (inc after-gt))))

          :else
          (subs line after-gt)))
      ;; Lazy continuation line has no `>` marker.
      line)))

(defn- strip-list-marker-prefix
  [^String line content-indent]
  (let [len (.length line)
        after-indent (loop [i 0
                            cols 0]
                       (if (and (< i len) (< cols 3) (= (.charAt line i) \space))
                         (recur (inc i) (inc cols))
                         i))
        after-marker (if (< after-indent len)
                       (let [ch (.charAt line after-indent)]
                         (cond
                           (#{\- \* \+} ch)
                           (inc after-indent)

                           (Character/isDigit ch)
                           (loop [j after-indent]
                             (if (and (< j len) (Character/isDigit (.charAt line j)))
                               (recur (inc j))
                               (if (and (< j len) (#{\. \)} (.charAt line j)))
                                 (inc j)
                                 after-indent)))

                           :else after-indent))
                       after-indent)]
    (if (> after-marker after-indent)
      (let [rest-line (subs line after-marker)
            target-after-marker (max 1 (- (long (or content-indent 2)) after-marker))]
        (strip-leading-up-to-spaces rest-line target-after-marker after-marker))
      line)))

(defn- strip-one-ancestor-prefix
  [{:keys [kind first-line content-indent]} ^String line line-idx]
  (case kind
    :blockquote (strip-blockquote-prefix line)
    :list_item (if (= line-idx first-line)
                 (strip-list-marker-prefix line content-indent)
                 (strip-leading-up-to-spaces line (long (or content-indent 2))))))

(defn- strip-ancestor-prefixes
  [ancestors ^String line line-idx]
  (reduce (fn [s ancestor]
            (strip-one-ancestor-prefix ancestor s line-idx))
          line
          ancestors))

(defn- reconstruct-nested-bytes
  [lines ancestors first-line last-line]
  (let [sb (StringBuilder.)]
    (doseq [line-idx (range first-line (inc last-line))]
      (let [{:keys [text eol]} (nth lines line-idx)
            stripped (strip-ancestor-prefixes ancestors text line-idx)]
        (.append sb stripped)
        (when (< line-idx last-line)
          (.append sb eol))))
    (let [bs (.getBytes (.toString sb) StandardCharsets/UTF_8)]
      (markdown/trim-container-bytes bs 0 (alength bs)))))

(defn- heading-style
  [^Heading node lines first-line last-line]
  (if (and (> last-line first-line)
           (let [last-text (:text (nth lines last-line))]
             (boolean (re-matches #"^ {0,3}(=+|-+)[ \t]*$" last-text))))
    :setext
    (if (<= (.getLevel node) 2)
      (let [first-text (:text (nth lines first-line))]
        (if (re-matches #"^ {0,3}#{1,6}([ \t]|$).*" first-text)
          :atx
          :setext))
      :atx)))

(defn- fenced-code-lang
  [^FencedCodeBlock node]
  (let [info (string/trim (or (.getInfo node) ""))]
    (when (seq info)
      (first (string/split info #"\s+")))))

(defn- container-kind-for
  [^Node node]
  (cond
    (instance? Paragraph node) :paragraph
    (instance? ListItem node) :list_item
    (instance? BlockQuote node) :blockquote
    (instance? FencedCodeBlock node) :fenced_code
    (instance? TableBlock node) :table
    :else nil))

(defn- extract-top-level-headings
  [^Document doc ^bytes raw-bytes lines byte-table]
  (let [children (node-children doc)
        raw-headings
        (into []
              (keep (fn [^Node child]
                      (when (instance? Heading child)
                        (when-let [[_ _ first-line last-line] (node-byte-span child byte-table)]
                          (let [[raw-start raw-end] (line-range->byte-bounds lines first-line last-line)
                                [bstart bend] (markdown/trim-container-bounds raw-bytes raw-start raw-end)]
                            {:level (.getLevel ^Heading child)
                             :style (heading-style child lines first-line last-line)
                             :text (render-node-plain child)
                             :byte-start bstart
                             :byte-end bend
                             :first-line first-line
                             :last-line last-line
                             :node child})))))
              children)
        slugged (markdown/assign-heading-slugs raw-headings)
        with-paths
        (:result
         (reduce (fn [{:keys [stack result]} h]
                   (let [lvl (:level h)
                         popped (into [] (take-while #(< (:level %) lvl) stack))
                         next-stack (conj popped h)
                         slug-path (mapv :slug next-stack)
                         base-path (mapv :base-slug next-stack)]
                     {:stack next-stack
                      :result (conj result (assoc h
                                                  :heading-path slug-path
                                                  :base-slug-path base-path))}))
                 {:stack []
                  :result []}
                 slugged))]
    with-paths))

(defn- compute-heading-sections
  [^Document doc ^bytes raw-bytes headings]
  (let [top-children (node-children doc)
        last-doc-end (alength raw-bytes)
        heading-by-node (medley/index-by :node headings)
        total-children (count top-children)]
    (into []
          (keep-indexed
           (fn [idx ^Node child]
             (when-let [h (get heading-by-node child)]
               (let [lvl (:level h)
                     end-idx (loop [j (inc idx)]
                               (if (>= j total-children)
                                 total-children
                                 (let [sib (nth top-children j)]
                                   (if-let [sh (get heading-by-node sib)]
                                     (if (<= (:level sh) lvl)
                                       j
                                       (recur (inc j)))
                                     (recur (inc j))))))
                     section-nodes (subvec top-children idx end-idx)
                     raw-start (:byte-start h)
                     raw-end (if (< end-idx total-children)
                               (let [next-h (get heading-by-node (nth top-children end-idx))]
                                 (:byte-start next-h))
                               last-doc-end)
                     [bstart bend] (markdown/trim-container-bounds raw-bytes raw-start raw-end)
                     ^bytes sliced (markdown/slice-bytes raw-bytes bstart bend)
                     slice-text (String. sliced StandardCharsets/UTF_8)]
                 {:kind :heading_section
                  :address {:kind :heading_section
                            :heading_path (:heading-path h)}
                  :heading-path (:heading-path h)
                  :base-slug-path (:base-slug-path h)
                  :slug (:slug h)
                  :base-slug (:base-slug h)
                  :heading-level (:level h)
                  :heading-style (:style h)
                  :heading-text (:text h)
                  :nested? false
                  :byte-start bstart
                  :byte-end bend
                  :raw-bytes sliced
                  :text slice-text
                  :rendered-text (render-nodes-plain section-nodes)})))
           top-children))))

(defn- heading-path-before-line
  [headings line-idx]
  (let [active (last (filter #(<= (:first-line %) line-idx) headings))]
    (if active
      [(:heading-path active) (:base-slug-path active)]
      [[] []])))

(defn- ancestor-entry
  [^Node node]
  (cond
    (instance? BlockQuote node)
    {:kind :blockquote
     :first-line (first-span-line node)}

    (instance? ListItem node)
    {:kind :list_item
     :first-line (first-span-line node)
     :content-indent (or (.getContentIndent ^ListItem node) 2)}

    :else nil))

(defn- collect-block-containers
  [^Document doc ^bytes raw-bytes lines byte-table headings]
  (let [counters (atom {})
        out (atom [])]
    (letfn [(walk-node [^Node node ancestors top-heading-path top-base-path]
              (doseq [^Node child (node-children node)]
                (let [nested? (boolean (seq ancestors))
                      [h-path b-path] (if nested?
                                        [top-heading-path top-base-path]
                                        (if-let [fl (first-span-line child)]
                                          (heading-path-before-line headings fl)
                                          [[] []]))
                      kind (container-kind-for child)]
                  (when kind
                    (when-let [[_ _ first-line last-line] (node-byte-span child byte-table)]
                      (let [counter-key [kind h-path]
                            idx (get @counters counter-key 0)
                            _ (swap! counters assoc counter-key (inc idx))
                            [raw-start raw-end] (line-range->byte-bounds lines first-line last-line)
                            [bstart bend] (markdown/trim-container-bounds raw-bytes raw-start raw-end)
                            ^bytes sliced (if nested?
                                            (reconstruct-nested-bytes lines ancestors first-line last-line)
                                            (markdown/slice-bytes raw-bytes bstart bend))
                            slice-text (String. sliced StandardCharsets/UTF_8)
                            lang (when (instance? FencedCodeBlock child)
                                   (fenced-code-lang child))
                            address (medley/assoc-some {:kind kind
                                                        :heading_path h-path
                                                        :index idx}
                                                       :lang lang)]
                        (swap! out conj
                               (medley/assoc-some {:kind kind
                                                   :address address
                                                   :heading-path h-path
                                                   :base-slug-path b-path
                                                   :index idx
                                                   :nested? nested?
                                                   :byte-start bstart
                                                   :byte-end bend
                                                   :raw-bytes sliced
                                                   :text slice-text
                                                   :rendered-text (render-node-plain child)}
                                                  :lang lang)))))
                  (let [next-ancestors (if-let [entry (ancestor-entry child)]
                                         (conj ancestors entry)
                                         ancestors)]
                    (when (or (instance? BlockQuote child)
                              (instance? BulletList child)
                              (instance? OrderedList child)
                              (instance? ListItem child))
                      (walk-node child next-ancestors h-path b-path))))))]
      (walk-node doc [] [] [])
      @out)))

(defn- parse-document-ast
  [^Parser parser-inst input {:keys [max-file-bytes max-ast-nodes]}]
  (result/let-ok [{:keys [^bytes raw-bytes ^String text]}
                  (utf8/decode-input input {:max-file-bytes max-file-bytes})]
    (let [doc (.parse parser-inst text)
          node-count (count-ast-nodes doc)]
      (if (and (some? max-ast-nodes) (> node-count (long max-ast-nodes)))
        (result/err :markdown/ast-too-large
                    (str "Parsed AST exceeds max_ast_nodes limit of " max-ast-nodes))
        (let [table (utf8/utf16->utf8-table text)
              lines (split-lines text table)]
          (result/ok {:raw-bytes raw-bytes
                      :text text
                      :doc doc
                      :byte-table table
                      :lines lines}))))))

(defn- public-heading
  [h]
  (dissoc h :node :first-line :last-line))

(defrecord CommonMarkAdapter [^Parser parser-inst limits])

(defn parse-document
  "Parses `input` (UTF-8 byte array or string) once into an immutable map
  holding `:containers` and `:rendered-text`, wrapped in a `citena.result`."
  [^CommonMarkAdapter adapter input]
  (result/map-ok
   (parse-document-ast (:parser-inst adapter) input (:limits adapter))
   (fn [{:keys [raw-bytes doc byte-table lines]}]
     (let [headings (extract-top-level-headings doc raw-bytes lines byte-table)
           sections (compute-heading-sections doc raw-bytes headings)
           blocks (collect-block-containers doc raw-bytes lines byte-table headings)
           containers (->> (concat sections blocks)
                           (sort-by (fn [c] [(:byte-start c)
                                             (if (= :heading_section (:kind c)) 0 1)
                                             (if (:nested? c) 1 0)
                                             (:byte-end c)]))
                           (vec))]
       {:containers containers
        :rendered-text (render-node-plain doc)}))))

(defn parse-containers
  "Parses `input` (UTF-8 byte array or string) into canonical container maps
  wrapped in a `citena.result` envelope."
  [^CommonMarkAdapter adapter input]
  (result/map-ok (parse-document adapter input) :containers))

(defn extract-headings
  "Extracts top-level ATX and Setext heading metadata wrapped in a
  `citena.result` envelope."
  [^CommonMarkAdapter adapter input]
  (result/map-ok
   (parse-document-ast (:parser-inst adapter) input (:limits adapter))
   (fn [{:keys [raw-bytes doc byte-table lines]}]
     (mapv public-heading
           (extract-top-level-headings doc raw-bytes lines byte-table)))))

(defn render-plain-text
  "Renders `input` using the normative cross-language AST plain-text walker
  wrapped in a `citena.result` envelope."
  [^CommonMarkAdapter adapter input]
  (result/map-ok
   (parse-document-ast (:parser-inst adapter) input (:limits adapter))
   (fn [{:keys [doc]}]
     (render-node-plain doc))))

(defn parser
  "Constructs a `CommonMarkAdapter` implementing `citena.parser/ContentParser`.

  Optional `:max-file-bytes` and `:max-ast-nodes` override `limits.*` from
  `resources/citena/defaults.yaml`."
  ([]
   (parser {}))
  ([{:keys [max-file-bytes max-ast-nodes]}]
   (let [default-limits (defaults/section :limits)]
     (->CommonMarkAdapter @default-parser-instance
                          {:max-file-bytes (if (some? max-file-bytes)
                                             max-file-bytes
                                             (:max_file_bytes default-limits))
                           :max-ast-nodes (if (some? max-ast-nodes)
                                            max-ast-nodes
                                            (:max_ast_nodes default-limits))}))))

(defn- merge-adjacent-spans
  [spans]
  (reduce (fn [acc [s e]]
            (cond
              (>= s e) acc
              (and (seq acc) (= (second (peek acc)) s))
              (conj (pop acc) [(first (peek acc)) e])
              :else
              (conj acc [s e])))
          []
          (sort-by (juxt first second) spans)))

(defn- collect-non-code-text-spans
  [^Document doc ^ints byte-table include-html?]
  (let [out (atom [])
        record-spans (fn [^Node node]
                       (doseq [^org.commonmark.node.SourceSpan sp (.getSourceSpans node)]
                         (let [start-u16 (.getInputIndex sp)
                               end-u16 (+ start-u16 (.getLength sp))]
                           (swap! out conj [(aget byte-table start-u16)
                                            (aget byte-table end-u16)]))))]
    (letfn [(walk-node [^Node node]
              (cond
                (or (instance? FencedCodeBlock node)
                    (instance? IndentedCodeBlock node)
                    (instance? Code node))
                nil

                (or (instance? HtmlBlock node)
                    (instance? HtmlInline node))
                (when include-html?
                  (when-let [[s e] (node-byte-span node byte-table)]
                    (swap! out conj [s e])))

                (instance? Text node)
                (record-spans node)

                :else
                (doseq [^Node child (node-children node)]
                  (walk-node child))))]
      (walk-node doc)
      (merge-adjacent-spans @out))))

(defn non-code-text-spans
  "Extracts sorted, merged raw UTF-8 byte spans `{:byte-start s :byte-end e :text str}`
  for all Markdown AST `Text` nodes, skipping fenced code blocks, indented code
  blocks, inline code spans, and (unless `:include-html? true`) raw HTML blocks
  and inlines.

  Returns a `citena.result` envelope."
  ([input]
   (non-code-text-spans (parser) input {}))
  ([^CommonMarkAdapter adapter input]
   (non-code-text-spans adapter input {}))
  ([^CommonMarkAdapter adapter input {:keys [include-html?] :or {include-html? false}}]
   (let [p (:parser-inst adapter)
         lims (:limits adapter)]
     (result/map-ok
      (parse-document-ast p input lims)
      (fn [{:keys [^bytes raw-bytes doc byte-table]}]
        (mapv (fn [[s e]]
                {:byte-start s
                 :byte-end e
                 :text (String. ^bytes (markdown/slice-bytes raw-bytes s e)
                                StandardCharsets/UTF_8)})
              (collect-non-code-text-spans doc byte-table (true? include-html?))))))))
