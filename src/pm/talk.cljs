(ns pm.talk
  "The talk log: what the twin, the creatures and the crew said, captioned
   and spoken. Pure: no atoms, no js/Date, no DOM. Never names a mirror."
  (:require [cljs.reader :as reader]
            [clojure.string :as str]
            [pm.world :as w]
            [pm.crew :as crew]
            [pm.crew-log :as cl]
            [pm.jumeaux :as j]
            [pm.content :as c]))

(def crew-kinds #{:crew-prompt :crew-status :crew-say :crew-log :crew-reply :crew-said})
(def prompt-states #{:pending :sending :allowed :declined :stale})
(def say-states #{:sending :sent :failed})
(def you "You")
(def cap 100)
(def default-surface-after-s 60)
(def roster-log-n 3)
(def caption-min-ms 2500)
(def caption-max-ms 9000)
(def caption-base-ms 1200)
(def caption-ms-per-char 60)

(def default-voice {:rate 1 :pitch 1 :lang "en-US"})

(def quiet-ms
  "A reload is not a new visit: within this window the twin's greeting
   isn't logged again, and a speaker repeating its last line isn't logged
   twice."
  (* 30 60 1000))

(def once-per-visit
  "The twin's events said once per visit (see quiet-ms)."
  #{:jack-in})

(def empty-talk
  {:entries [] :n 0 :seen 0 :open? false :voice? false :queue-end 0
   :last-hal nil :last-say {} :crew-last {} :log-at 0})

(defn caption-ms [text]
  (let [len (if (string? text) (count text) 0)]
    (-> (+ caption-base-ms (* caption-ms-per-char len))
        (max caption-min-ms)
        (min caption-max-ms))))

(defn say-text [world mirror-id now]
  (str/join " · " (keep :say (w/markers world mirror-id now))))

(defn- finite-number? [n]
  (and (number? n) (js/isFinite n)))

(defn- non-blank-str? [s]
  (and (string? s) (not (str/blank? s))))

(defn- valid-prev-at? [v]
  (or (nil? v) (finite-number? v)))

(defn- valid-consumed? [v]
  (or (nil? v)
      (and (vector? v) (= 2 (count v)) (keyword? (first v)) (finite-number? (second v)))))

(defn chore-record [entry]
  (when (map? entry)
    (let [r (select-keys entry [:id :mirror :chore :at :prev-at :consumed])]
      (when (and (non-blank-str? (:id r))
                 (keyword? (:mirror r))
                 (keyword? (:chore r))
                 (finite-number? (:at r))
                 (valid-prev-at? (:prev-at r))
                 (valid-consumed? (:consumed r)))
        r))))

(defn box?
  "True for a request (has a keyword :asks) or a click-chores chore line."
  [e]
  (boolean (and (map? e) (or (keyword? (:asks e)) (= :chore (:kind e))))))

(defn box-chore
  "The chore the box is for: (:asks e) for a request, (:chore (:chore e)) for
   a chore line. Nil for a non-box."
  [e]
  (when (map? e)
    (cond
      (keyword? (:asks e)) (:asks e)
      (= :chore (:kind e)) (:chore (:chore e))
      :else nil)))

(defn append [talk {:keys [who text kind mirror event asks]} now]
  (let [talk (or talk empty-talk)]
    (if-not (and (non-blank-str? who) (non-blank-str? text) (finite-number? now))
      talk
      (let [{:keys [n queue-end open?]} talk
            n'      (inc n)
            start   (max now queue-end)
            end     (+ start (caption-ms text))
            k       (if (keyword? kind) kind :other)
            entry   (cond-> {:n n' :who who :text text :at now :kind k
                              :show-at start :show-until end}
                      (keyword? mirror) (assoc :mirror mirror)
                      (keyword? event)  (assoc :event event)
                      (keyword? asks)   (assoc :asks asks :done? false))
            entries (vec (take-last cap (conj (:entries talk) entry)))]
        (cond-> (assoc talk :entries entries :n n' :queue-end end)
          open? (assoc :seen n'))))))

(defn add-chore
  "Append a checkbox entry for a counted chore. No show keys (never
   captioned), and :queue-end is untouched."
  [talk log-entry who now]
  (let [talk (or talk empty-talk)
        r    (chore-record log-entry)]
    (if-not (and r (non-blank-str? who) (finite-number? now))
      talk
      (let [{:keys [n open?]} talk
            n'      (inc n)
            entry   {:n n' :who who :text (str who "'s " (name (:chore r))) :at now :kind :chore
                      :mirror (:mirror r) :chore r :done? true}
            entries (vec (take-last cap (conj (:entries talk) entry)))]
        (cond-> (assoc talk :entries entries :n n')
          open? (assoc :seen n'))))))

(defn- record-less-open?
  "The only kind of box that can lose its box: a request with no answer yet."
  [e]
  (and (keyword? (:asks e)) (not (true? (:done? e))) (nil? (:chore e))))

(defn open-box
  "The latest open box for [m c]: the latest entry with mirror m, box chore
   c, and :done? not true. Else nil."
  [talk m c]
  (let [talk (or talk empty-talk)]
    (last (filter (fn [e] (and (box? e) (= m (:mirror e)) (= c (box-chore e))
                               (not (true? (:done? e)))))
                  (:entries talk)))))

(defn- strip-unasked [entries id asks]
  (let [asks-set (set asks)]
    (mapv (fn [e]
            (if (and (record-less-open? e) (= id (:mirror e)) (not (contains? asks-set (:asks e))))
              (dissoc e :asks :done?)
              e))
          entries)))

(defn- supersede [entries id c]
  (mapv (fn [e]
          (if (and (record-less-open? e) (= id (:mirror e)) (= c (:asks e)))
            (dissoc e :asks :done?)
            e))
        entries))

(defn- latest-mirror-entry [entries id]
  (last (filter #(and (= id (:mirror %)) (not= :chore (:kind %))) entries)))

(defn- adopt
  "Old histories: a standing line that matches today's request text, and has
   no box yet, becomes the request."
  [talk id s c]
  (let [latest (latest-mirror-entry (:entries talk) id)]
    (if (and latest (= s (:text latest)) (nil? (:asks latest)))
      (update talk :entries
              (fn [entries]
                (mapv (fn [e] (if (= (:n latest) (:n e)) (assoc e :asks c :done? false) e))
                      entries)))
      talk)))

(defn observe [talk world now]
  (let [talk (or talk empty-talk)
        t1   (let [h     (:hal world)
                    text  (:text h)
                    until (:until h)]
               (if (and (string? text) (number? until) (number? now) (< now until)
                        (not= [text until] (:last-hal talk)))
                 (let [ev      (:event h)
                       recent? (some (fn [e] (and (= :hal (:kind e))
                                                  (number? (:at e)) (< (- now (:at e)) quiet-ms)
                                                  (contains? once-per-visit ev)
                                                  (or (= ev (:event e))
                                                      ;; history saved before entries carried :event
                                                      (and (nil? (:event e)) (= text (:text e))))))
                                     (:entries talk))]
                   (cond-> (assoc talk :last-hal [text until])
                     (not recent?) (append {:who (j/twin (j/names world)) :text text :kind :hal :event ev} now)))
                 talk))]
    (reduce
      (fn [t id]
        (let [s    (say-text world id now)
              prev (get-in t [:last-say id])
              asks (w/asks world id now)
              c    (first asks)]
          (if (not= s prev)
            (let [t' (-> t
                         (assoc-in [:last-say id] s)
                         (update :entries strip-unasked id asks))]
              (cond
                (str/blank? s) t'
                (some? c)
                (let [m (get-in world [:mirrors id])]
                  (-> t'
                      (update :entries supersede id c)
                      (append {:who    (or (:name m) (name id))
                               :text   s
                               :kind   (if (keyword? (:kind m)) (:kind m) :creature)
                               :mirror id
                               :asks   c}
                              now)))
                :else
                (let [m (get-in world [:mirrors id])]
                  (append t' {:who    (or (:name m) (name id))
                              :text   s
                              :kind   (if (keyword? (:kind m)) (:kind m) :creature)
                              :mirror id}
                             now))))
            (if (and (non-blank-str? s) (some? c) (nil? (open-box t id c)))
              (adopt t id s c)
              t))))
      t1
      (sort (keys (:mirrors world))))))

(defn caption [talk now]
  (when (number? now)
    (let [talk (or talk empty-talk)]
      (last (filter (fn [e]
                      (let [sa (:show-at e) su (:show-until e)]
                        (and (number? sa) (number? su) (<= sa now) (< now su))))
                    (:entries talk))))))

(defn caption-text [entry]
  (when entry
    (str (:who entry) " — " (:text entry))))

(defn entry [talk n]
  (first (filter #(= n (:n %)) (:entries (or talk empty-talk)))))

(defn set-done [talk n done? record]
  (let [talk (or talk empty-talk)
        idx  (first (keep-indexed (fn [i e] (when (and (= n (:n e)) (box? e)) i))
                                   (:entries talk)))]
    (if (nil? idx)
      talk
      (update-in talk [:entries idx]
                 (fn [e] (cond-> (assoc e :done? done?)
                           (map? record) (assoc :chore record)))))))

(defn link-chore
  "A counted chore ticks the latest open box for [mirror chore], or, when
   nothing asked for it, gets its own line."
  [talk log-entry who now]
  (let [r (chore-record log-entry)]
    (if (nil? r)
      (or talk empty-talk)
      (let [talk (or talk empty-talk)]
        (if-let [e (open-box talk (:mirror r) (:chore r))]
          (set-done talk (:n e) true r)
          (add-chore talk log-entry who now))))))

(def quiet-kinds
  "Entries that aren't messages to the player (status flips, the crew log,
   the player's own lines, a member's own prose summary): they never count
   as unread."
  #{:crew-log :crew-status :crew-say :crew-said})

(defn counts?
  "Does this entry count as a message the player hasn't read?"
  [e]
  (and (not (contains? quiet-kinds (:kind e))) (not= you (:who e))))

(defn unread [talk]
  (let [talk (or talk empty-talk)]
    (if (:open? talk)
      0
      (count (filter #(and (> (:n %) (:seen talk)) (counts? %)) (:entries talk))))))

(defn unread-by
  "Unread lines per contact (the phone's contacts list): contact -> count of
   that contact's lines newer than the last time its thread was open
   (:seen-by), leaving out the quiet crew log and the player's own lines.
   `contact-of` maps an entry to its contact (pm.ui/entry-contact) or nil."
  [talk contact-of]
  (let [talk (or talk empty-talk)
        seen (or (:seen-by talk) {})]
    (reduce (fn [acc e]
              (if-let [c (and (counts? e) (contact-of e))]
                (if (> (:n e) (get seen c 0)) (update acc c (fnil inc 0)) acc)
                acc))
            {} (:entries talk))))

(defn mark-seen
  "The player is looking at `contact`'s thread: everything in it so far is read."
  [talk contact]
  (let [talk (or talk empty-talk)]
    (if (keyword? contact)
      (assoc-in talk [:seen-by contact] (:n talk))
      talk)))

(defn badge-text [talk]
  (let [u (unread talk)]
    (cond
      (zero? u) ""
      (> u 99)  "99+"
      :else     (str u))))

(defn open-panel [talk]
  (let [talk (or talk empty-talk)]
    (assoc talk :open? true :seen (:n talk))))

(defn close-panel [talk]
  (let [talk (or talk empty-talk)]
    (assoc talk :open? false :seen (:n talk))))

(defn toggle-panel [talk]
  (let [talk (or talk empty-talk)]
    (if (:open? talk) (close-panel talk) (open-panel talk))))

(defn toggle-voice [talk]
  (update (or talk empty-talk) :voice? not))

(defn close-key? [key open? tag]
  (boolean (and (= key "Escape") open?
                (not (contains? #{"INPUT" "TEXTAREA" "SELECT"} tag)))))

(defn clock-text [at offset-min]
  (if-not (finite-number? at)
    ""
    (let [off  (if (number? offset-min) offset-min 0)
          ms   (mod (+ at (* off 60000)) 86400000)
          h    (js/Math.floor (/ ms 3600000))
          m    (js/Math.floor (/ (mod ms 3600000) 60000))
          h12  (let [r (mod h 12)] (if (zero? r) 12 r))
          mm   (if (< m 10) (str "0" m) (str m))
          ampm (if (< h 12) "AM" "PM")]
      (str h12 ":" mm " " ampm))))

(defn chore-label [entry offset-min]
  (when entry
    (str (:text entry) " · " (clock-text (:at (:chore entry)) offset-min))))

(defn box-label
  "The checkbox label for any box entry: a chore line keeps chore-label; a
   request shows who and what was said, plus the past tense and time once
   answered. Nil for a non-box."
  [entry offset-min past]
  (cond
    (= :chore (:kind entry)) (chore-label entry offset-min)
    (keyword? (:asks entry))
    (let [base (str (:who entry) " · " (:text entry))]
      (if (true? (:done? entry))
        (str base " · " past " " (clock-text (:at (:chore entry)) offset-min))
        base))
    :else nil))

(defn- append-crew
  "Append a crew-line entry. No show keys (never captioned), and
   :queue-end is untouched."
  [talk crew-entry]
  (let [{:keys [n open?]} talk
        n'      (inc n)
        entry'  (assoc crew-entry :n n')
        entries (vec (take-last cap (conj (:entries talk) entry')))]
    (cond-> (assoc talk :entries entries :n n')
      open? (assoc :seen n'))))

(def prompt-preview-max 160)

(defn prompt-preview
  "A prompt's command, read as the row shows it: the first ~160 chars,
   then \"…\" when there's more."
  [text]
  (if (<= (count text) prompt-preview-max)
    text
    (str (subs text 0 (dec prompt-preview-max)) "…")))

(defn- crew-prompt-text [p]
  (if (= :bash (:kind p))
    (str "wants to run " (prompt-preview (:text p)))
    (str "is waiting at a prompt: " (prompt-preview (str/replace (:text p) "\n" " / ")))))

(defn- stale-pending [entries member eff]
  (mapv (fn [e]
          (if (and (= :crew-prompt (:kind e)) (= member (:member e)) (= :pending (:state e))
                   (not= eff (:id (:prompt e))))
            (assoc e :state :stale)
            e))
        entries))

(defn- stale-missing [entries agent-ids]
  (mapv (fn [e]
          (if (and (= :crew-prompt (:kind e)) (= :pending (:state e))
                   (not (contains? agent-ids (:member e))))
            (assoc e :state :stale)
            e))
        entries))

(defn policy
  "What the fielding rules look like right now: whether the 'I'll answer'
   switch is on, and how long the twin gets before a benign prompt
   surfaces."
  [crew-talk hold]
  (let [n (:surface-after-s crew-talk)
        n (if (and (number? n) (<= 0 n 3600)) n default-surface-after-s)]
    {:hold? (cl/hold-on? hold) :surface-after-s n}))

(defn surfaced?
  "True when prompt should be shown to the player under policy: hold is
   on, it's risky or unreadable, its age is unknown, or it's been waiting
   past :surface-after-s."
  [prompt now policy]
  (let [surface-s (let [n (:surface-after-s policy)]
                     (if (and (number? n) (<= 0 n 3600)) n default-surface-after-s))]
    (boolean
      (or (true? (:hold? policy))
          (not= :bash (:kind prompt))
          (true? (:risky prompt))
          (not (integer? (:since prompt)))
          (>= (- now (:since prompt)) (* 1000 surface-s))))))

(defn observe-crew
  "talk, folding in the latest crew.edn: a prompt line per newly surfaced
   member, a status line when one finishes, and staling of prompt lines
   that no longer apply. Identical to `talk` when nothing changes. The
   3-arity surfaces every prompt at once, matching v0's behaviour."
  ([talk crew-state now] (observe-crew talk crew-state now {:hold? true :surface-after-s 60}))
  ([talk crew-state now policy]
   (let [talk (or talk empty-talk)]
     (if (or (nil? crew-state) (not (crew/fresh? crew-state now)))
       talk
       (let [agents (:agents crew-state)
             titles (:titles crew-state)
             talk1  (update talk :entries stale-missing (set (keys agents)))
             result (reduce
                      (fn [t m]
                        (let [s       (:status (get agents m))
                              p       (:prompt (get agents m))
                              last    (get-in t [:crew-last m])
                              who     (get titles m (name m))
                              last-id (:prompt-id last)
                              eff     (cond
                                        (and (= s :blocked) p) (:id p)
                                        (= s :blocked) last-id
                                        :else nil)
                              t       (update t :entries stale-pending m eff)
                              id      (:id p)
                              show?   (and (= s :blocked) (some? p) (surfaced? p now policy))
                              t       (if (and show? (not= id last-id))
                                        (append-crew t {:who who :text (crew-prompt-text p) :at now
                                                         :kind :crew-prompt :member m :prompt p :state :pending})
                                        t)
                              t       (if (and (= s :done) (some? last) (not= :done (:status last)))
                                        (append-crew t {:who who :text "done" :at now :kind :crew-status :member m})
                                        t)
                              x       (cond
                                        (and (= s :blocked) p) (if (or show? (= id last-id)) id nil)
                                        (= s :blocked) last-id
                                        :else nil)]
                          (assoc-in t [:crew-last m] {:status s :prompt-id x})))
                      talk1
                      (sort (keys agents)))]
         (if (= result talk) talk result))))))

(defn allowable-kind?
  [e]
  (and (= :bash (:kind (:prompt e))) (false? (:risky (:prompt e)))))

(defn allowable? [e]
  (and (= :crew-prompt (:kind e)) (= :pending (:state e)) (allowable-kind? e)))

(defn- clean-note [note]
  (when (string? note)
    (let [t (str/trim note)]
      (when-not (str/blank? t) t))))

(defn crew-send
  "Allow, deny or reply to a pending crew-prompt entry n. Only that entry
   changes; anything else leaves talk unchanged (identical)."
  [talk n action note]
  (let [talk (or talk empty-talk)
        e    (entry talk n)]
    (if-not (and e (= :crew-prompt (:kind e)) (= :pending (:state e))
                 (contains? #{:allow :deny :approve :always} action)
                 (or (= action :deny)
                     (= action :approve)
                     (and (= action :allow) (allowable? e))
                     (and (= action :always) (integer? (:always (:prompt e))))))
      talk
      (let [note' (when (= action :deny) (clean-note note))]
        (if (and note' (> (count note') 1000))
          talk
          (let [idx (first (keep-indexed (fn [i x] (when (= n (:n x)) i)) (:entries talk)))]
            (update-in talk [:entries idx]
                       (fn [x] (cond-> (-> x (dissoc :error :note) (assoc :state :sending :action action))
                                 note' (assoc :note note'))))))))))

(defn crew-result
  "Resolve a :sending crew-prompt or crew-say entry n with the bridge's
   outcome. Anything else leaves talk unchanged (identical)."
  [talk n outcome now]
  (let [talk (or talk empty-talk)
        e    (entry talk n)]
    (if-not (and e (= :sending (:state e)))
      talk
      (let [idx    (first (keep-indexed (fn [i x] (when (= n (:n x)) i)) (:entries talk)))
            result (:result outcome)
            reason (:reason outcome)]
        (update-in talk [:entries idx]
                   (fn [x]
                     (case (:kind x)
                       :crew-prompt
                       (case result
                         :ok (assoc x :state (if (contains? #{:allow :approve :always} (:action x)) :allowed :declined)
                                    :answered-at now)
                         :stale (assoc x :state :stale)
                         :error (-> x (dissoc :action :note) (assoc :state :pending :error reason))
                         x)
                       :crew-say
                       (case result
                         :ok (assoc x :state :sent)
                         (:stale :error) (assoc x :state :failed :error (or reason "refused"))
                         x)
                       x)))))))

(defn crew-say
  "Append a You → member line, in :sending state."
  [talk member who text now]
  (let [talk (or talk empty-talk)
        t    (when (string? text) (str/trim text))]
    (if-not (and (keyword? member) (non-blank-str? who) (string? t) (not (str/blank? t)) (<= (count t) 1000))
      talk
      (append-crew talk {:who you :text t :at now :kind :crew-say :member member :to who :state :sending}))))

(defn demo-member-line
  "The pointer line a crew member answers with in the demo build (no
   bridge, no real agent behind the walker): resources/estate.edn's
   :member-talk :demo, with {twin} filled from :jumeaux. Nil when there's
   no usable line; never throws."
  [world]
  (let [t (get-in world [:member-talk :demo])]
    (when (non-blank-str? t)
      (c/fill t {:twin (j/twin (j/names world))}))))

(defn say-reply
  "on-say's whole decision for a say to `member`: post to the bridge as
   today (dev build), or -- only when `demo?` is true -- resolve it
   locally, to the twin (demo-ask! answers) or to a member (its one
   pointer line from demo-member-line, or none when there isn't one)."
  [demo? member twin-agent world]
  (cond
    (not (keyword? member)) nil
    (not (true? demo?)) {:post? true}
    (and (keyword? twin-agent) (= member twin-agent))
    {:post? false :outcome {:result :ok} :reply :twin}
    :else
    (let [line (demo-member-line world)]
      (if (some? line)
        {:post? false :outcome {:result :ok} :reply :member :text line}
        {:post? false :outcome {:result :ok} :reply nil}))))

(defn crew-reply
  "Append a crew member's answer in its own thread: the mirror of
   crew-say, for the demo's local reply."
  [talk member who text now]
  (let [talk (or talk empty-talk)
        t    (when (string? text) (str/trim text))]
    (if-not (and (keyword? member) (non-blank-str? who) (non-blank-str? t) (finite-number? now))
      talk
      (append-crew talk {:who who :text t :at now :kind :crew-reply :member member}))))

(defn prompt-waiting?
  "True when some crew-prompt entry is waiting on the player or the
   bridge: drives the red badge."
  [talk]
  (let [talk (or talk empty-talk)]
    (boolean (some #(and (= :crew-prompt (:kind %)) (contains? #{:pending :sending} (:state %)))
                   (:entries talk)))))

(defn crew-controls
  "The old bash-only Allow/No controls: nil for a non-bash (:unknown)
   prompt, which prompt-controls alone now handles."
  [e bridge-on?]
  (when (and (= :crew-prompt (:kind e)) (contains? #{:pending :sending} (:state e))
             (= :bash (:kind (:prompt e))))
    (case (:state e)
      :sending {:allow? (allowable-kind? e) :disabled? true :hint "sending…"}
      :pending {:allow? (allowable? e) :disabled? (not bridge-on?) :hint (when-not bridge-on? "bridge off")})))

(defn prompt-controls
  "Allow / Always / No controls for any pending or sending crew-prompt,
   bash or unknown alike (GDD: every permission prompt is answerable in
   the game; a risky or unknown one still gets Allow, it's the player's
   call). :always? is true only when the dialog itself offered a \"don't
   ask again\" option."
  [e bridge-on?]
  (when (and (= :crew-prompt (:kind e)) (contains? #{:pending :sending} (:state e)))
    (let [always? (integer? (:always (:prompt e)))]
      (case (:state e)
        :sending {:allow? true :always? always? :disabled? true :hint "sending…"}
        :pending {:allow? true :always? always? :disabled? (not bridge-on?)
                  :hint (when-not bridge-on? "bridge off")}))))

(defn- name-of [action]
  (case action :allowed "allowed" :declined "declined" nil))

(defn- mark-answered
  "Marks every pending/sending/stale, not-yet-marked crew-prompt entry for
   [member prompt-id] with who answered it, and stales it if it was pending."
  [entries member prompt-id at by]
  (mapv (fn [e]
          (if (and (= :crew-prompt (:kind e)) (= member (:member e))
                   (= prompt-id (:id (:prompt e)))
                   (contains? #{:pending :sending :stale} (:state e))
                   (nil? (:by e))
                   (let [since (let [s (:since (:prompt e))] (if (integer? s) s (:at e)))]
                     (>= at (- since 5000))))
            (cond-> (assoc e :by by)
              (= :pending (:state e)) (assoc :state :stale))
            e))
        entries))

(defn observe-log
  "talk, folding in new state/crew-log.edn entries: marks any matching
   surfaced prompt line as already answered, and logs a quiet line for
   each of the twin's recent answers. Every entry is upgraded (a legacy
   :hal/:michael :by reads as :twin/:player) before use. Identical to
   `talk` when there's nothing new."
  ([talk log crew-state now] (observe-log talk log crew-state now nil))
  ([talk log crew-state now jum]
   (let [talk   (or talk empty-talk)
         log-at (let [v (:log-at talk)] (if (integer? v) v 0))
         new    (when (sequential? log) (filter #(> (:at %) log-at) log))]
     (if (empty? new)
       talk
       (reduce
         (fn [t x0]
           (let [x   (cl/upgrade-entry x0)
                 t'  (update t :entries mark-answered (:member x) (:prompt-id x) (:at x) (:by x))
                 who (get-in crew-state [:titles (:member x)] (name (:member x)))
                 t'' (if (and (= :twin (:by x)) (> (:at x) (- now quiet-ms)))
                       (append-crew t' {:who (j/twin jum) :text (str (name-of (:action x)) " `" (:text x) "` for " who)
                                         :at (:at x) :kind :crew-log :member (:member x) :log x})
                       t')]
             (assoc t'' :log-at (:at x))))
         talk
         new)))))

(defn observe-said
  "talk, folding in state/crew-said.edn: for every member with a newer
   last-said item than it's shown before, one quiet :crew-said line (the
   member's own end-of-turn summary, GDD-free: no badge, no caption).
   Identical to `talk` when nothing's newer."
  [talk said crew-state now]
  (let [talk (or talk empty-talk)]
    (if-not (and (map? said) (map? (:said said)))
      talk
      (let [titles (if (map? crew-state) (:titles crew-state) {})
            result (reduce
                     (fn [t m]
                       (let [since (get-in t [:said-at m] 0)
                             news  (filter #(and (map? %) (integer? (:at %)) (> (:at %) since))
                                           (get-in said [:said m]))]
                         (if (empty? news)
                           t
                           (-> (reduce (fn [t2 it]
                                         (if (> (:at it) (- now quiet-ms))
                                           (append-crew t2 {:who (get titles m (name m)) :text (:text it)
                                                             :at (:at it) :kind :crew-said :member m
                                                             :question? (true? (:question? it))})
                                           t2))
                                       t (sort-by :at news))
                               (assoc-in [:said-at m] (reduce max since (map :at news)))))))
                     talk
                     (sort (keys (:said said))))]
        (if (= result talk) talk result)))))

(def said-grace-ms
  "Tolerance between a said item's :at and the agent's :since: a few ms of
   skew between the two timestamps never clears the \"!\" on its own."
  5000)

(defn said-questions
  "Every idle/done member with an unanswered question as its last-said line, as
   {member-name-string {:text :since}} (pm.world's asks-player shape, GDD
   §3.1): the member's row and walker get the \"!\". Clears when the
   member goes working again well after the question, or the player has
   already replied (a :crew-say for it, :sending or :sent). {} on a stale
   or missing crew-state."
  [talk crew-state now]
  (let [talk (or talk empty-talk)]
    (if (or (nil? crew-state) (not (crew/fresh? crew-state now)))
      {}
      (let [entries (:entries talk)
            last-said (fn [m] (last (filter #(and (= :crew-said (:kind %)) (= m (:member %))) entries)))
            replied?  (fn [m at] (boolean (some #(and (= :crew-say (:kind %)) (= m (:member %))
                                                        (contains? #{:sending :sent} (:state %))
                                                        (>= (:at %) at))
                                                 entries)))]
        (into {}
              (keep (fn [[m a]]
                      (when (contains? #{:idle :done} (:status a))
                        (when-let [e (last-said m)]
                          (when (and (true? (:question? e))
                                     (or (not (integer? (:since a)))
                                         (<= (:since a) (+ (:at e) said-grace-ms)))
                                     (not (replied? m (:at e))))
                            [(name m) {:text (:text e) :since (:at e)}])))))
              (:agents crew-state))))))

(defn observe-says
  "talk, folding in world's :says (pm.world's speech markers, keyed by
   agent name string): a quiet :crew-reply line in a member's thread for
   every `hal-say --as <member>` line newer than the one shown before.
   Skips the twin's own agent (its say is heard elsewhere, not relayed
   into a member's thread). Identical to `talk` when nothing's newer."
  [talk world]
  (let [talk (or talk empty-talk)
        says (:says world)]
    (if-not (map? says)
      talk
      (let [walkers    (:walkers world)
            twin-name  (get-in world [:jumeaux :twin :name])
            twin-agent (:agent (first (filter #(= twin-name (:name %)) walkers)))
            result     (reduce
                         (fn [t agent-str]
                           (let [s       (get says agent-str)
                                 walker  (first (filter #(= agent-str (name (:agent %))) walkers))
                                 agent   (:agent walker)
                                 text    (:text s)
                                 at      (:since s)
                                 prev-at (get-in t [:says-at agent-str])]
                             (if (and (some? agent) (not= agent twin-agent)
                                      (non-blank-str? text) (finite-number? at)
                                      (or (nil? prev-at) (> at prev-at)))
                               (let [who (or (:name walker)
                                             (get-in world [:crew :titles (keyword agent-str)])
                                             agent-str)]
                                 ;; the same line again (a sample question the bridge replays on
                                 ;; every load, walked over again) isn't a new line (Michael, Nov 27:
                                 ;; "Rocks: round or jagged?" nine times in Le Critique's thread)
                                 (cond-> (assoc-in t [:says-at agent-str] at)
                                   (not= (str/trim text) (:text (last (filter #(and (= :crew-reply (:kind %)) (= (keyword agent) (:member %)))
                                                                   (:entries t)))))
                                   (crew-reply (keyword agent) who text at)))
                               t)))
                         talk
                         (sort (keys says)))]
        (if (= result talk) talk result)))))

(defn log-label
  "The roster's past-entries line for a crew-log.edn entry."
  ([x offset-min] (log-label x offset-min nil))
  ([x offset-min jum]
   (let [who (case (cl/role (:by x)) :twin (j/twin jum) :player "You" "")]
     (str who " " (name-of (:action x)) " `" (:text x) "` · " (clock-text (:at x) offset-min)))))

(defn crew-label
  "The line for a crew entry, or nil for a non-crew entry."
  ([e offset-min] (crew-label e offset-min nil))
  ([e offset-min jum]
   (case (:kind e)
     :crew-prompt
     (let [risky (:risky (:prompt e))
           base  (str (when risky "⚠ ") (:who e) " · " (:text e))]
       (str base
            (case (:state e)
              :pending   (str (when risky (str " · " (j/twin jum) " reviews this one"))
                               (when-let [err (:error e)] (str " · not sent: " err)))
              :sending   " · sending…"
              :allowed   (str " · ☑ " (if (= :always (:action e)) "always allowed" "allowed")
                               " " (clock-text (:answered-at e) offset-min))
              :declined  (str " · ✕ declined " (clock-text (:answered-at e) offset-min)
                               (when-let [note (:note e)] (str " · “" note "”")))
              :stale     (str " · already answered"
                               (case (cl/role (:by e)) :twin (str " by " (j/twin jum)) :player " by you" ""))
              "")))
     :crew-status (str (:who e) " · " (:text e))
     :crew-say
     (str "You → " (:to e) ": " (:text e)
          (case (:state e)
            :sending " · sending…"
            :sent    ""
            :failed  (str " · not sent: " (:error e))
            ""))
     :crew-log (str (:who e) " " (:text e) " · " (clock-text (:at e) offset-min))
     :crew-reply (str (:who e) " · " (:text e))
     :crew-said (if (:question? e) (str (:who e) " asks: " (:text e)) (str (:who e) " · " (:text e)))
     nil)))

(defn with-questions
  "Roster `rows` with each pending ask_player question (GDD §3.1) attached
   as :question, the text the agent asked, from `asks` (pm.world's
   :asks-player, keyed by agent name string). The row shows it, so the \"!\"
   comes with what it's asking."
  [rows asks]
  (mapv (fn [row]
          (if-let [q (get-in asks [(name (:member row)) :text])]
            (assoc row :question q)
            row))
        rows))

(defn crew-roster
  "The 💭 roster strip: every crew member, walker or not. `asked` (a set
   of member keywords with a pending ask_player question, GDD §3.1, §2.1)
   opens the say… box for that row even when Herdr's own status wouldn't --
   a real question always gets an answer. The 5/6-arity also marks which
   rows are expanded and attaches each one's recent log."
  ([crew-state now bridge-on?]
   (crew-roster crew-state now bridge-on? #{}))
  ([crew-state now bridge-on? asked]
   (if (nil? crew-state)
     []
     (let [fresh?  (crew/fresh? crew-state now)
           agents  (:agents crew-state)
           titles  (:titles crew-state)
           members (sort (into (set (keys titles)) (keys agents)))]
       (mapv (fn [m]
               (let [st (if (and fresh? (contains? agents m)) (:status (get agents m)) :unknown)]
                 {:member m :who (get titles m (name m)) :status st
                  ;; a member with a question up can always be answered -- in the demo too,
                  ;; where there's no bridge: the answer applies locally and the sample
                  ;; question stays answered (Michael: clicked the "!", "didn't have the
                  ;; place to type"). Plain chat still needs the bridge.
                  :say? (or (contains? asked m) (and bridge-on? (contains? #{:idle :done} st)))}))
             members))))
  ([crew-state now bridge-on? log expanded]
   (crew-roster crew-state now bridge-on? log expanded #{}))
  ([crew-state now bridge-on? log expanded asked]
   (mapv (fn [row]
           (let [expanded? (contains? (or expanded #{}) (:member row))]
             (assoc row :expanded? expanded?
                    :log (if expanded? (cl/for-member log (:member row) roster-log-n) []))))
         (crew-roster crew-state now bridge-on? asked))))

(def twin-think-ms 600000)   ; a say to the twin counts as "thinking" this long without a reply

(defn twin-thinking?
  "True from the moment a say to the twin went out (a :crew-say for his
   :member, sent or sending) until his reply shows up as a :say (`says`,
   pm.world's :says, keyed by agent name string) newer than it, or
   twin-think-ms pass. The twin's dot isn't a Herdr status: this is it."
  [talk says twin-agent now]
  (let [sent  (->> (:entries (or talk empty-talk))
                   (filter #(and (= :crew-say (:kind %)) (= twin-agent (:member %))
                                 (contains? #{:sent :sending} (:state %)) (number? (:at %))))
                   (map :at) (reduce max 0))
        reply (or (get-in says [(name twin-agent) :since]) 0)]
    (and (pos? sent) (> sent reply) (< (- now sent) twin-think-ms))))

(defn with-walkers
  "Adds a row for every estate walker Herdr doesn't list -- the demo, where
   there is no crew state at all, or a member whose pane is gone. `walkers`
   are pm.world's [{:agent :name}]; `twin` (the twin's agent keyword) is
   left to with-twin; `asked` opens the say… box for a member with a
   question up (Michael, in the demo: Le Critique's \"!\" had nowhere to be
   answered). Status is :unknown; the dot comes from the walker's own look.
   `open?` (the demo build) opens every member's say… box: with no bridge the
   say resolves locally (say-reply)."
  ([rows walkers twin asked] (with-walkers rows walkers twin asked false))
  ([rows walkers twin asked open?]
   (let [have (set (map :member rows))]
     (into (vec rows)
           (for [{:keys [agent name]} walkers
                 :when (and (keyword? agent) (not= agent twin) (not (contains? have agent)))]
             {:member agent :who (or name (clojure.core/name agent)) :status :unknown
              :say? (or (true? open?) (contains? (set asked) agent))})))))

(defn with-twin
  "Adds the twin's row to the roster (GDD §2.1): the twin lives in a Hermes chat,
   not a Herdr pane, so Herdr never lists him. `twin` is the estate walker
   named as the twin (pm.world/twin-walker, {:agent :name}); nil leaves the
   roster alone. Its say… box is always open: with the bridge on, the bridge
   passes the words on; without one he answers himself that he can't hear
   from here (pm.world/no-bridge-line). `thinking?` shows him :working
   from a say until he answers."
  ([rows twin bridge-on?] (with-twin rows twin bridge-on? false))
  ([rows twin _bridge-on? thinking?]
   (if (and (map? twin) (keyword? (:agent twin))
            (not-any? #(= (:agent twin) (:member %)) rows))
     (conj (vec rows) {:member (:agent twin) :who (:name twin) :status (if thinking? :working :idle)
                       :say? true :expanded? false :log []})
     (vec rows))))

(defn gone?
  "True when e belongs to a crew member who's no longer in a fresh
   crew-state (they left). Stale or missing crew-state never fades a line."
  [e crew-state now]
  (boolean
    (and (contains? crew-kinds (:kind e))
         (keyword? (:member e))
         (map? crew-state)
         (crew/fresh? crew-state now)
         (let [titles (:titles crew-state)
               present (if (map? titles) (set (keys titles)) (set (keys (:agents crew-state))))]
           (not (contains? present (:member e)))))))

(defn hold-switch
  "The 'I'll answer' checkbox's state, driven by hold.edn, never a local
   guess."
  ([hold bridge-on? ui] (hold-switch hold bridge-on? ui nil))
  ([hold bridge-on? ui jum]
   (let [checked?  (cl/hold-on? hold)
         sending?  (true? (:sending? ui))
         disabled? (or (not bridge-on?) sending?)
         hint      (cond
                     (not bridge-on?) "bridge off"
                     sending? "sending…"
                     (string? (:error ui)) (str "not sent: " (:error ui))
                     checked? (str "you answer; " (j/twin jum) " holds off")
                     :else (str (j/twin jum) " answers the easy ones"))]
     {:checked? checked? :disabled? disabled? :hint hint})))

(defn- valid-rate? [v] (and (number? v) (<= 0.1 v 10)))
(defn- valid-pitch? [v] (and (number? v) (<= 0 v 2)))
(defn- valid-lang? [v] (non-blank-str? v))

(defn- layer-voice [base layer]
  (cond-> base
    (valid-rate? (:rate layer))   (assoc :rate (:rate layer))
    (valid-pitch? (:pitch layer)) (assoc :pitch (:pitch layer))
    (valid-lang? (:lang layer))   (assoc :lang (:lang layer))))

(defn voice-for [world entry]
  (let [kind-layer   (get-in world [:voices (:kind entry)])
        mirror-layer (get-in world [:mirrors (:mirror entry) :voice])]
    (-> default-voice
        (layer-voice kind-layer)
        (layer-voice mirror-layer))))

(defn call-line?
  "Is talk entry `e` a line the call with `with` speaks? Its contact is
   `with` and it's a message (counts?: not the quiet crew log, a status
   flip, or the player's own line)."
  [e contact-of with]
  (boolean (and (keyword? with) (= with (contact-of e)) (counts? e))))

(defn call-lines
  "The entries a call with `with` should speak: newer than `since-n`, from
   `with` (call-line?), in :n order."
  [talk contact-of with since-n]
  (if (nil? talk)
    []
    (let [since-n (if (number? since-n) since-n 0)]
      (filterv #(and (> (:n %) since-n) (call-line? % contact-of with)) (:entries talk)))))

(defn call-voice
  "The voice a call with `with` speaks entry `e` in. A creature's line (e
   has a keyword :mirror) uses voice-for, the same as today. Any other
   line uses the twin's voice (voice-for world {:kind :hal}) with the
   :voice of the walker whose :agent is `with` layered on top (each field
   only when valid, as layer-voice already checks)."
  [world with e]
  (if (keyword? (:mirror e))
    (voice-for world e)
    (let [base   (voice-for world {:kind :hal})
          walker (first (filter #(= with (:agent %)) (:walkers world)))]
      (if-let [v (:voice walker)]
        (layer-voice base v)
        base))))

(defn save-text [talk]
  (let [talk (or talk empty-talk)]
    (pr-str {:v 1 :n (:n talk) :seen (:seen talk) :seen-by (:seen-by talk) :crew-last (:crew-last talk) :log-at (:log-at talk)
             :entries (mapv #(select-keys % [:n :who :text :at :kind :mirror :event :chore :done? :asks
                                               :member :prompt :state :action :note :answered-at :error :to
                                               :by :log :question?])
                             (:entries talk))})))

(defn- valid-restored-entry? [e]
  (and (map? e)
       (pos-int? (:n e))
       (non-blank-str? (:who e))
       (non-blank-str? (:text e))
       (finite-number? (:at e))
       (keyword? (:kind e))
       (cond
         (= :chore (:kind e))
         (and (some? (chore-record (:chore e))) (boolean? (:done? e)))

         (= :crew-log (:kind e))
         (and (keyword? (:member e)) (cl/valid-entry? (cl/upgrade-entry (:log e))))

         (contains? crew-kinds (:kind e))
         (and (keyword? (:member e))
              (case (:kind e)
                :crew-prompt (and (crew/valid-prompt? (:prompt e)) (contains? prompt-states (:state e)))
                :crew-status true
                :crew-say (and (non-blank-str? (:to e)) (contains? say-states (:state e)))
                :crew-reply true
                :crew-said (boolean? (:question? e))))

         :else true)))

(defn- clean-restored-entry [e]
  (if (contains? crew-kinds (:kind e))
    (case (:kind e)
      :crew-prompt
      (let [sending? (= :sending (:state e))
            base     (select-keys e [:n :who :text :at :kind :member :prompt])
            by-role  (cl/role (:by e))]
        (cond-> (assoc base :state (if sending? :pending (:state e)))
          (and (not sending?) (keyword? (:action e)))       (assoc :action (:action e))
          (and (not sending?) (string? (:note e)))          (assoc :note (:note e))
          (and (not sending?) (number? (:answered-at e)))   (assoc :answered-at (:answered-at e))
          (some? by-role)                                   (assoc :by by-role)))
      :crew-status (select-keys e [:n :who :text :at :kind :member])
      :crew-say
      (let [sending? (= :sending (:state e))
            state    (if sending? :failed (:state e))]
        (cond-> (assoc (select-keys e [:n :who :text :at :kind :member :to]) :state state)
          sending? (assoc :error "not confirmed")
          (and (not sending?) (string? (:error e))) (assoc :error (:error e))))
      :crew-log (assoc (select-keys e [:n :who :text :at :kind :member]) :log (cl/upgrade-entry (:log e)))
      :crew-reply (select-keys e [:n :who :text :at :kind :member])
      :crew-said (select-keys e [:n :who :text :at :kind :member :question?]))
    (let [base (cond-> (select-keys e [:n :who :text :at :kind])
                 (keyword? (:mirror e)) (assoc :mirror (:mirror e))
                 (keyword? (:event e))  (assoc :event (:event e))
                 (= :chore (:kind e))   (assoc :chore (chore-record (:chore e)) :done? (:done? e)))]
      (if (keyword? (:asks e))
        (let [cleaned-chore (chore-record (:chore e))]
          (cond-> (assoc base :asks (:asks e)
                         :done? (and (true? (:done? e)) (some? cleaned-chore)))
            cleaned-chore (assoc :chore cleaned-chore)))
        base))))

(defn- drop-repeats
  "Drop an entry when the same speaker said the same text as its previous
   entry within quiet-ms (reloads used to log the scene again). Boxes
   (chore lines and requests) and crew lines pass through untouched and
   aren't tracked, so two with the same text a minute apart both stay."
  [entries]
  (:out (reduce (fn [{:keys [out last]} e]
                  (if (or (box? e) (contains? crew-kinds (:kind e)))
                    {:out (conj out e) :last last}
                    (let [k [(:who e) (:mirror e)]
                          p (get last k)]
                      (if (and p (= (:text p) (:text e)) (< (- (:at e) (:at p)) quiet-ms))
                        {:out out :last last}
                        {:out (conj out e) :last (assoc last k e)}))))
                {:out [] :last {}}
                entries)))

(defn- valid-crew-last-entry? [v]
  (and (map? v)
       (contains? crew/statuses (:status v))
       (let [p (:prompt-id v)]
         (or (nil? p) (and (string? p) (boolean (re-matches #"^[0-9a-f]{40}$" p)))))))

(defn- clean-crew-last [m]
  (if (map? m)
    (into {}
          (keep (fn [[k v]] (when (and (keyword? k) (valid-crew-last-entry? v)) [k v])))
          m)
    {}))

(defn- last-says
  "What each creature last said, from the history: a standing bubble that
   hasn't changed since isn't logged again. Boxes aren't bubbles."
  [entries]
  (into {} (for [e entries :when (and (keyword? (:mirror e)) (not= :chore (:kind e)))]
             [(:mirror e) (:text e)])))

(defn- said-ats
  "What each member's last-shown crew-said item's :at was, from the
   history: reconstructed rather than stored, like last-says."
  [entries]
  (into {} (for [e entries :when (= :crew-said (:kind e))] [(:member e) (:at e)])))

(defn restore [text]
  (let [m (try (reader/read-string text) (catch :default _ nil))]
    (if-not (and (map? m) (= 1 (:v m)))
      empty-talk
      (let [raw         (:entries m)
            raw         (if (sequential? raw) raw [])
            entries     (->> raw
                              (filter valid-restored-entry?)
                              (map clean-restored-entry)
                              (sort-by :n)
                              drop-repeats
                              (take-last cap)
                              vec)
            max-entry-n (if (seq entries) (:n (peek entries)) 0)
            n-m         (:n m)
            n-candidate (if (and (integer? n-m) (>= n-m 0)) n-m 0)
            n           (max n-candidate max-entry-n 0)
            seen-m      (:seen m)
            seen        (if (integer? seen-m)
                          (-> seen-m (max 0) (min n))
                          n)
            log-at-m    (:log-at m)
            log-at      (if (and (integer? log-at-m) (>= log-at-m 0)) log-at-m 0)
            ;; what was read per thread (the roster's unread badges), so a reload
            ;; doesn't bring every line back as unread (Michael)
            seen-by     (into {} (for [[c v] (when (map? (:seen-by m)) (:seen-by m))
                                       :when (and (keyword? c) (integer? v))]
                                   [c (-> v (max 0) (min n))]))
            said-at     (said-ats entries)]
        (cond-> (assoc empty-talk :entries entries :n n :seen seen :log-at log-at
                       :last-say (last-says entries)
                       :crew-last (clean-crew-last (:crew-last m)))
          (seq seen-by) (assoc :seen-by seen-by)
          (seq said-at) (assoc :said-at said-at))))))
