(ns pm.bricks
  "Interop for the crew walkers: SOMA mannequins by default (kinematic
   stand-in figures with `?kinematic`, or while/if MotionBricks fails) — retargeted to a glTF character when a walker
   names one — driven by one shared MotionBricks model, both steered clear of
   statics and each other by pm.motion's planner (pm.avoid's geometry). No
   rules live here — pm.motion decides, this namespace only moves three.js
   objects and the MotionBricks characters to match."
  (:require [pm.three :as t]
            [pm.motion :as m]
            [pm.avoid :as a]
            [pm.plan :as p]
            [pm.scene :as scene]
            [pm.feet :as f]
            [pm.crew :as crew]
            [pm.tint :as tint]
            [pm.creature-spike :as cs]
            [clojure.string :as str]))

(def say-gap 0.5)   ; metres between a walker's nameplate and its speech plate

(defonce !state
  (atom {:status nil :walkers [] :views [] :ground-meshes [] :frame 0
         :cfg nil :statics [] :pcfg nil :plan-acc 0 :paths nil :ds 1.0
         :colors nil :root nil :started? false
         :gate m/empty-gate :jobs {} :raw nil}))

(defonce !gltf-loader (atom nil))

(declare fallback! swap-in! install-gate! run-gate!)

(defn- part-color [kw]
  (get scene/palette kw))

(defn- build-figure! [heading tint colors]
  (let [^js fig (t/group {:rot [0 heading 0]})
        hexes   (mapv #(m/recolor-hex % colors) (m/figure-hexes scene/palette tint))]
    (doseq [[k part] (map-indexed vector (:parts m/figure))]
      (t/add! fig (t/stand-in {:shape (:shape part)
                                :size  (:size part)
                                :color (nth hexes k)
                                :pos   (:at part)
                                :rot   (mapv p/radians (:rot part))})))
    fig))

(defn- build-view! [^js root ds w]
  (let [[x z] (:pos w)
        y     (:y w)
        ^js fig (build-figure! (:heading w) (:tint w) (:colors w))
        _       (t/set-scale! fig ds)
        ;; Nameplates: bigger and lighter than the creatures' signs, so names and
        ;; status dots read at a distance (Michael: "the contrast is low").
        ^js lbl (t/label {:text (:name w) :height (:height scene/plate)
                           :canvas (:canvas scene/plate) :font-max (:font-max scene/plate)
                           :border (part-color :bubble-ink)
                           :paper (part-color :bubble-paper) :ink (part-color :bubble-ink)
                           :pos [0 (m/label-height nil ds) 0]})
        ;; The speech plate: what the walker last said (a :say event), above the
        ;; nameplate in the same look; hidden until there is something to say.
        ^js say (t/label {:text "" :height (:height scene/plate)
                           :canvas [1280 128] :font-max (:font-max scene/plate)
                           :border (part-color :bubble-ink)
                           :paper (part-color :bubble-paper) :ink (part-color :bubble-ink)
                           :pos [0 (+ (m/label-height nil ds) say-gap) 0]})
        ^js anchor (t/group {:name (str "pm-walkers/" (name (:id w))) :pos [x (or y 0) z]})]
    (t/add! anchor fig lbl say)
    (t/set-visible! anchor (some? y))
    (t/add! root anchor)
    {:anchor anchor :figure fig :char nil :sent nil :label lbl :say say :said nil :top nil}))

;; -- ?paths debug overlay ----------------------------------------------------

(defn- static-path-line! [^js ground-meshes cfg c]
  (let [[cx cz] (:at c)
        hits (t/down-hits ground-meshes cx cz 40)
        gy   (or (m/ground-height hits (:ground cfg)) 0)
        y    (+ gy 0.05)
        pts  (mapv (fn [[x z]] [x y z]) (a/circle-points (:at c) (:r c) 24))]
    (t/polyline pts (part-color :path-static))))

(defn- walker-path-lines! [w]
  (let [[x z] (:pos w) y (+ (or (:y w) 0) 0.05)
        gp    (m/goal-point w)
        aim   (or (:aim w) (:pos w))
        s     (:senses w)]
    {:circle (t/polyline (mapv (fn [[cx cz]] [cx y cz]) (a/circle-points [x z] (:radius w) 24))
                          (part-color :path-walker))
     :goal   (t/polyline [[x y z] [(first gp) y (second gp)]] (part-color :path-walker))
     :aim    (t/polyline [[x y z] [(first aim) y (second aim)]] (part-color :path-aim))
     :cone   (t/polyline (mapv (fn [[cx cz]] [cx y cz])
                                (m/cone-points [x z] (m/facing w) (:sight-m s) (:sight-deg s) 16))
                          (part-color :path-sight))
     :hear   (t/polyline (mapv (fn [[cx cz]] [cx y cz]) (a/circle-points [x z] (:hear-m s) 24))
                          (part-color :path-hear))}))

(defn- build-paths! [^js root ground-meshes cfg statics walkers]
  (let [^js paths-root (t/group {:name "pm-paths"})
        static-lines (mapv (fn [c]
                              (let [^js l (static-path-line! ground-meshes cfg c)]
                                (t/add! paths-root l)
                                l))
                            statics)
        walker-lines (mapv (fn [w]
                              (let [{:keys [circle goal aim cone hear]} (walker-path-lines! w)]
                                (t/add! paths-root circle goal aim cone hear)
                                {:circle circle :goal goal :aim aim :cone cone :hear hear}))
                            walkers)
        ^js creature-line (t/polyline (mapv (fn [[cx cz]] [cx 0 cz]) (a/circle-points [0 0] 1 24))
                                       (part-color :path-creature))]
    (t/set-visible! creature-line false)
    (t/add! paths-root creature-line)
    (t/add! root paths-root)
    {:root paths-root :statics static-lines :walkers walker-lines :creature creature-line}))

(defn- update-paths! [paths walkers extras]
  (when paths
    (doseq [[w lines] (map vector walkers (:walkers paths))]
      (let [[x z] (:pos w) y (+ (or (:y w) 0) 0.05)
            gp    (m/goal-point w)
            aim   (or (:aim w) (:pos w))
            s     (:senses w)]
        (t/set-polyline! (:circle lines) (mapv (fn [[cx cz]] [cx y cz]) (a/circle-points [x z] (:radius w) 24)))
        (t/set-polyline! (:goal lines) [[x y z] [(first gp) y (second gp)]])
        (t/set-polyline! (:aim lines) [[x y z] [(first aim) y (second aim)]])
        (t/set-polyline! (:cone lines) (mapv (fn [[cx cz]] [cx y cz])
                                              (m/cone-points [x z] (m/facing w) (:sight-m s) (:sight-deg s) 16)))
        (t/set-polyline! (:hear lines) (mapv (fn [[cx cz]] [cx y cz]) (a/circle-points [x z] (:hear-m s) 24)))
        (t/set-line-color! (:hear lines) (part-color (if (:glance w) :path-glance :path-hear)))))
    (if-let [c (first extras)]
      (do
        (t/set-polyline! (:creature paths)
                          (mapv (fn [[cx cz]] [cx (+ (or (:y c) 0) 0.05) cz])
                                (a/circle-points (:at c) (:r c) 24)))
        (t/set-visible! (:creature paths) true))
      (t/set-visible! (:creature paths) false))))

;; -- glTF body loading ---------------------------------------------------------

(defn- gltf-loader!
  "One memoized GLTFLoader promise per page, created on first use."
  []
  (or @!gltf-loader
      (let [p (-> ((js/Function. "u" "return import(u)") "three/addons/loaders/GLTFLoader.js")
                  (.then (fn [^js mod] (new (.-GLTFLoader mod)))))]
        (reset! !gltf-loader p)
        p)))

(defn- load-body!
  "A promise that never rejects: #js {:scene obj}, #js {:error reason}, or
   nil when the walker names no :character."
  [w]
  (let [ch (:character w)]
    (if (nil? ch)
      (js/Promise.resolve nil)
      (-> (gltf-loader!)
          (.then (fn [^js loader] (.loadAsync loader (:file ch))))
          (.then (fn [^js gltf] #js {:scene (.-scene gltf)}))
          (.catch (fn [e] #js {:error (m/short-reason (or (.-message e) e))}))))))

;; -- start! -------------------------------------------------------------------

(defn start!
  "No-op if already started (hot reload) or there are no walkers."
  [^js h world]
  (when (and (not (:started? @!state)) (seq (m/walkers world)))
    (let [cfg          (m/config world)
          acfg         (m/avoid-config world)
          fcfg         (f/feet-config world)
          legs         (f/legs world)
          search       (.. js/window -location -search)
          feet?        (m/url-flag? search "feet")
          pcfg         {:speed (:speed cfg) :horizon-s (:horizon-s acfg)
                        :step-max (:step-max fcfg)
                        :ground-at (fn [x z]
                                     (let [gm (:ground-meshes @!state)]
                                       (when (seq gm) (m/ground-height (t/down-hits gm x z 40) (:ground cfg)))))}
          ds           (m/display-scale world)
          statics      (a/statics world)
          ^js root     (t/group {:name "pm-walkers"})
          _            (t/add! (.-scene h) root)
          ground-meshes (t/find-meshes (.-scene h) #(m/ground-name? % (:ground cfg)))
          sample       (fn [w]
                         (let [[x z] (:pos w)
                               hits  (t/down-hits ground-meshes x z 40)]
                           (m/settle (m/sense-ground w hits (:ground cfg)) 0)))
          walkers      (mapv sample (m/walkers world))
          views        (mapv #(build-view! root ds %) walkers)
          paths        (when (m/paths-flag? search)
                         (build-paths! root ground-meshes cfg statics walkers))]
      (reset! !state {:status {:mode :kinematic} :walkers walkers :views views
                       :ground-meshes ground-meshes :frame 0 :cfg cfg
                       :statics statics :pcfg pcfg :plan-acc 0 :paths paths :ds ds
                       :legs legs :fcfg fcfg :feet? feet?
                       :colors (crew/colors world)
                       :root root :started? true})
      (when (and (m/bricks-flag? (.. js/window -location -search)) (:bricks cfg))
        (swap! !state assoc :status {:mode :loading :progress 0})
        (try
          (-> (js/Promise.resolve nil)
              (.then (fn [_] ((js/Function. "u" "return import(u)") (:lib (:bricks cfg)))))
              (.then
                (fn [^js mod]
                  (let [b         (:bricks cfg)
                        ^js C     (.-MotionBricksCharacter mod)
                        chars     (mapv (fn [_] (C. (cond-> #js {:rig (name (:rig b)) :model (:model b) :shadows true}
                                                                         (keyword? (:backend b)) (doto (aset "backend" (name (:backend b))))))) walkers)]
                    (doseq [^js c chars]
                      (set! (.-onError c) fallback!))
                    (swap! !state update :views
                           (fn [vs] (mapv (fn [v c] (assoc v :char c)) vs chars)))
                    (let [^js first-c (first chars)
                          on-progress (fn [stage l t]
                                        (when-let [f (m/load-fraction stage l t)]
                                          (swap! !state assoc-in [:status :progress] f)))
                          model-promise (-> (.load first-c on-progress)
                                             (.then (fn [_]
                                                      (js/Promise.all
                                                        (into-array (mapv (fn [^js c] (.loadFrom c first-c)) (rest chars)))))))
                          bodies-promise (js/Promise.all (into-array (mapv load-body! walkers)))]
                      (-> (js/Promise.all #js [model-promise bodies-promise])
                          (.then
                            (fn [^js results]
                              (let [bodies   (vec (aget results 1))
                                    outcomes (mapv
                                               (fn [w ^js c r]
                                                 (let [ch (:character w)]
                                                   (cond
                                                     (nil? ch)
                                                     (do (.setMannequin c)
                                                         (do (tint/tint-object! (.-object c) (:tint w)) (tint/recolor-object! (.-object c) (:colors w)))
                                                         {:top (t/top-y (.-object c)) :error nil :rig :soma})

                                                     (and r (.-scene r))
                                                     (let [key (m/rig-key (:rig ch))
                                                           rig (aget (.-CHARACTER_RIGS mod) key)]
                                                       (if (nil? rig)
                                                         (do (.setMannequin c)
                                                             (do (tint/tint-object! (.-object c) (:tint w)) (tint/recolor-object! (.-object c) (:colors w)))
                                                             {:top (t/top-y (.-object c))
                                                              :error {:name (:name w) :reason (str "no rig " key)}
                                                              :rig :soma})
                                                         (try
                                                           (.setCharacter c (.-scene r) rig)
                                                           {:top (t/top-y (.-object c)) :error nil :rig (:rig ch)}
                                                           (catch :default e
                                                             (.setMannequin c)
                                                             (do (tint/tint-object! (.-object c) (:tint w)) (tint/recolor-object! (.-object c) (:colors w)))
                                                             {:top (t/top-y (.-object c))
                                                              :error {:name (:name w) :reason (m/short-reason (or (.-message e) e))}
                                                              :rig :soma}))))

                                                     :else
                                                     (do (.setMannequin c)
                                                         (do (tint/tint-object! (.-object c) (:tint w)) (tint/recolor-object! (.-object c) (:colors w)))
                                                         {:top (t/top-y (.-object c))
                                                          :error {:name (:name w) :reason (.-error r)}
                                                          :rig :soma}))))
                                               walkers chars bodies)
                                    tops   (mapv :top outcomes)
                                    errors (into [] (keep :error) outcomes)
                                    rigs   (mapv :rig outcomes)]
                                (install-gate! first-c)
                                (swap-in! h chars tops errors rigs))))
                          (.catch (fn [e] (fallback! e))))))))
              (.catch (fn [e] (fallback! e))))
          (catch :default e (fallback! e)))))))

(defn- install-gate!
  "Wraps the SharedEngine's .generate behind the generation gate, so at most
   one MotionBricks generation starts per frame. Logs and runs ungated if the
   vendored engine doesn't expose a .generate fn to wrap."
  [^js first-c]
  (let [^js engine (.-engine first-c)]
    (if (fn? (.-generate engine))
      (let [raw (.bind (.-generate engine) engine)]
        (swap! !state assoc :raw raw)
        (set! (.-generate engine)
              (fn [ctx tgt opt]
                (js/Promise.
                  (fn [res rej]
                    (let [[gate id] (m/gate-enqueue (:gate @!state))]
                      (swap! !state assoc :gate gate)
                      (swap! !state update :jobs assoc id
                             {:ctx ctx :tgt tgt :opt opt :res res :rej rej
                              :enq (js/performance.now)})))))))
      (js/console.info "Prime Meridian: MotionBricks engine has no .generate to gate; running ungated"))))

(defn- run-gate!
  "Starts at most one queued MotionBricks generation this frame."
  [frame]
  (let [{:keys [gate jobs raw]} @!state]
    (when raw
      (let [[gate' id] (m/gate-start gate frame)]
        (swap! !state assoc :gate gate')
        (when id
          (let [{:keys [ctx tgt opt res rej enq]} (get jobs id)]
            (swap! !state update :jobs dissoc id)
            (-> (raw ctx tgt opt)
                (.then (fn [^js result]
                         (set! (.-inferenceMs result) (- (js/performance.now) enq))
                         (swap! !state update :gate m/gate-done id)
                         (res result)))
                (.catch (fn [e]
                          (swap! !state update :gate m/gate-done id)
                          (rej e))))))))))

(defn- apply-command! [^js c w cmd]
  (when cmd
    (case (first cmd)
      :move (let [[tx tz] (second cmd)] (.moveTo c (t/vec3 [tx (:y w) tz]) "walk"))
      :stop (.stop c))))

(defn- v3- [[ax ay az] [bx by bz]] [(- ax bx) (- ay by) (- az bz)])

(defn- resolve-side [^js obj side-chain names]
  (when side-chain
    (when-let [bones (f/leg-bones side-chain names)]
      (let [^js hip   (t/by-name obj (:hip bones))
            ^js knee  (t/by-name obj (:knee bones))
            ^js ankle (t/by-name obj (:ankle bones))
            ^js toe   (when (:toe bones) (t/by-name obj (:toe bones)))]
        (when (and hip knee ankle)
          {:hip hip :knee knee :ankle ankle :toe toe})))))

(defn- build-feet-markers! [^js root]
  (let [mk (fn [color] (let [^js s (t/stand-in {:shape :sphere :size [0.06 0.06 0.06]
                                                 :color color :pos [0 0 0]})]
                          (t/add! root s)
                          s))]
    {:left  {:ground (mk (part-color :feet-ground)) :target (mk (part-color :feet-target))}
     :right {:ground (mk (part-color :feet-ground)) :target (mk (part-color :feet-target))}}))

(defn- foot-ray [gm [ax _ az] ray prefixes move]
  (if (f/needs-ray? (:xz ray) [ax az] move)
    (let [[g n] (or (f/ground-hit (t/down-hits-n gm ax az 40) prefixes) [nil nil])]
      {:xz [ax az] :g g :n n})
    ray))

(defn- solve-leg! [bones target tilt]
  (let [^js hip (:hip bones) ^js knee (:knee bones) ^js ankle (:ankle bones)
        q (t/world-quat ankle)
        H (t/world-pos hip) K (t/world-pos knee) A (t/world-pos ankle)
        pole (when (:toe bones) (v3- (t/world-pos (:toe bones)) A))
        s (f/two-bone H K A target pole)]
    (t/aim-bone! hip (v3- K H) (v3- (:knee s) H))
    (let [K2 (t/world-pos knee) A2 (t/world-pos ankle)]
      (t/aim-bone! knee (v3- A2 K2) (v3- (:ankle s) K2)))
    (t/set-world-quat! ankle q)
    (let [{:keys [axis angle]} tilt]
      (when (and (number? angle) (> angle 0) (some? axis))
        (t/tilt-bone! ankle axis angle)))))

(defn- foot-ik! [w view dt fcfg ds prefixes gm]
  (let [^js c (:char view)
        ^js obj (.-object c)
        {:keys [left right]} (:legs view)]
    (t/update-world! obj)
    (let [oy (.-y (.-position obj))
          A-left  (t/world-pos (:ankle left))
          A-right (t/world-pos (:ankle right))
          [ray0-left ray0-right] (:rays view)
          ray-left  (foot-ray gm A-left ray0-left prefixes (:ray-move fcfg))
          ray-right (foot-ray gm A-right ray0-right prefixes (:ray-move fcfg))
          input {:obj-y oy :base (:y w)
                 :feet [{:ankle A-left  :g (:g ray-left)  :n (:n ray-left)  :a0 (:a0 left)}
                        {:ankle A-right :g (:g ray-right) :n (:n ray-right) :a0 (:a0 right)}]}
          r (f/foot-frame (:feet view) input fcfg ds dt)
          [target-left target-right] (:targets r)
          [tilt-left tilt-right] (:tilts r)]
      (set! (.-y (.-position obj)) (:obj-y r))
      (t/update-world! obj)
      (solve-leg! left target-left tilt-left)
      (solve-leg! right target-right tilt-right)
      (when-let [markers (:feet-markers view)]
        (let [[alx _ alz] A-left [arx _ arz] A-right]
          (when (number? (:g ray-left))
            (t/set-pos! (:ground (:left markers)) [alx (:g ray-left) alz]))
          (t/set-pos! (:target (:left markers)) target-left)
          (when (number? (:g ray-right))
            (t/set-pos! (:ground (:right markers)) [arx (:g ray-right) arz]))
          (t/set-pos! (:target (:right markers)) target-right)))
      {:ground (:ground r) :state (:state r) :rays [ray-left ray-right]})))

(defn- swap-in!
  [^js h chars tops char-errors rigs]
  (let [{:keys [walkers views root ds legs feet?]} @!state
        views' (mapv
                 (fn [w view ^js c top rig]
                   (let [[x z] (:pos w) y (:y w)
                         ^js obj (.-object c)]
                     (t/set-scale! obj ds)
                     (t/set-pos! obj [x (or y 0) z])
                     (t/set-yaw! obj (:heading w))
                     (t/add! root obj)
                     (t/update-world! obj)
                     (t/set-visible! (:figure view) false)
                     (t/set-pos! (:label view) [0 (m/label-height top ds) 0])
                     (t/set-pos! (:say view) [0 (+ (m/label-height top ds) say-gap) 0])
                     (let [cmd (m/steer-command nil w)
                           chain (get legs rig)
                           names (t/object-names obj)
                           obj-y (or y 0)
                           left  (resolve-side obj (:left chain) names)
                           right (resolve-side obj (:right chain) names)
                           walker-legs (when (and left right)
                                         {:left  (assoc left :a0 (- (second (t/world-pos (:ankle left))) obj-y))
                                          :right (assoc right :a0 (- (second (t/world-pos (:ankle right))) obj-y))})]
                       (when (nil? walker-legs)
                         (js/console.info "Prime Meridian: no leg bones for" (:name w) "- keeping root-ray height"))
                       (apply-command! c w cmd)
                       (-> view
                           (assoc :char c :sent cmd :top top)
                           (assoc :legs walker-legs :feet (f/feet-init) :rays [nil nil])
                           (cond-> (and feet? walker-legs) (assoc :feet-markers (build-feet-markers! root)))))))
                 walkers views chars tops rigs)
        ^js first-c (first chars)
        gen-ms (.. first-c -stats -averageInferenceMs)]
    (swap! !state assoc :views views'
           :status {:mode :bricks :backend (.-backend first-c) :walkers (count chars)
                    :gen-ms (when (number? gen-ms) gen-ms)
                    :char-errors (vec char-errors)})))

(defn- fallback!
  "Ignored when the status is already :failed or :kinematic."
  [e]
  (when-not (contains? #{:failed :kinematic} (:mode (:status @!state)))
    (js/console.warn "Prime Meridian: motion bricks failed" e)
    (let [{:keys [views root ds]} @!state]
      (doseq [view views]
        (when-let [^js c (:char view)]
          (try (.dispose c) (catch :default _ nil))
          (when-let [^js obj (.-object c)]
            (t/remove! root obj)))
        (t/set-visible! (:figure view) true)
        (t/set-pos! (:label view) [0 (m/label-height nil ds) 0])
        (t/set-pos! (:say view) [0 (+ (m/label-height nil ds) say-gap) 0]))
      (swap! !state assoc
             :views (mapv #(dissoc % :char :sent) views)
             :status {:mode :failed :reason (m/short-reason (or (.-message e) e))}
             :gate m/empty-gate :jobs {}))))

(defn- tick-kinematic! [dt extras]
  (let [{:keys [walkers views statics pcfg plan-acc]} @!state
        [ws acc] (m/advance walkers statics pcfg dt plan-acc extras)
        ws       (mapv #(m/settle % dt) ws)]
    (doseq [[w view] (map vector ws views)]
      (let [[x z] (:pos w) y (:y w)
            ^js anchor (:anchor view) ^js fig (:figure view)]
        (t/set-pos! anchor [x (or y 0) z])
        (t/set-yaw! fig (:heading w))
        (t/set-visible! anchor (some? y))))
    (swap! !state assoc :walkers ws :plan-acc acc)))

(defn- tick-bricks! [dt frame extras]
  (try
    (run-gate! frame)
    (let [{:keys [walkers views statics pcfg plan-acc fcfg ds cfg ground-meshes]} @!state
          before walkers
          after  (mapv (fn [w view]
                          (let [^js c (:char view)
                                ^js v (.getPosition c)
                                pos   [(.-x v) (.-z v)]]
                            (m/follow w pos (.-idle c) dt)))
                        before views)
          [ws acc] (m/replan before after statics pcfg dt plan-acc extras)
          ws     (mapv #(m/settle % dt) ws)
          steps  (mapv
                   (fn [w view]
                     (let [^js c (:char view)
                           cmd (m/steer-command (:sent view) w)]
                       (apply-command! c w cmd)
                       (.update c dt)
                       (let [[x z] (:pos w) y (:y w)
                             ^js obj (.-object c)]
                         (if (:legs view)
                           (let [res (foot-ik! w view dt fcfg ds (:ground cfg) ground-meshes)]
                             (t/set-pos! (:anchor view) [x (or y 0) z])
                             {:ground (:ground res)
                              :view (-> view
                                        (assoc :feet (:state res) :rays (:rays res))
                                        (cond-> cmd (assoc :sent cmd)))})
                           (do
                             (set! (.-y (.-position obj)) y)
                             (t/set-pos! (:anchor view) [x (or y 0) z])
                             {:ground nil :view (cond-> view cmd (assoc :sent cmd))})))))
                   ws views)
          ws'    (mapv (fn [w step] (if-let [g (:ground step)] (assoc w :ground g) w)) ws steps)
          views' (mapv :view steps)]
      (swap! !state assoc :walkers ws' :views views' :plan-acc acc)
      (swap! !state update :status assoc :queue (m/gate-queued (:gate @!state)))
      (when-let [^js c0 (:char (first views'))]
        (let [gen-ms (.. c0 -stats -averageInferenceMs)]
          (when (number? gen-ms)
            (swap! !state update :status assoc :gen-ms gen-ms)))))
    (catch :default e (fallback! e))))

(def plate-near-m
  "A walker's name and speech plates hide while the camera is closer than
   this: up close they're world-size signs that fill the screen (Michael,
   Nov 27, the CREW flights). The body still shows."
  3.5)

(defn- hide-near-plates! [^js h]
  (when-let [^js cam (.-camera h)]
    (let [^js cp (.-position cam)]
      (doseq [view (:views @!state)]
        (let [^js a (:anchor view)]
          (when a
            (let [^js ap (.-position a)
                  dx (- (.-x cp) (.-x ap)) dy (- (.-y cp) (+ 1.6 (.-y ap))) dz (- (.-z cp) (.-z ap))
                  far? (> (js/Math.sqrt (+ (* dx dx) (* dy dy) (* dz dz))) plate-near-m)]
              ;; the material's own switch, so the sprite's visible (empty say = hidden) is untouched
              (doseq [^js sp [(:label view) (:say view)]]
                (when-let [^js mat (some-> sp .-material)]
                  (set! (.-visible mat) far?))))))))))

(defn tick!
  "Call every frame with dt capped at 0.1. No-op before start!."
  [^js h dt]
  (when (:started? @!state)
    (let [extras (cs/obstacles)
          {:keys [frame cfg ground-meshes]} @!state
          ground-meshes (if (and (empty? ground-meshes) (zero? (mod frame 60)))
                          (let [gm (t/find-meshes (.-scene h) #(m/ground-name? % (:ground cfg)))]
                            (swap! !state assoc :ground-meshes gm)
                            gm)
                          ground-meshes)]
      (when (seq ground-meshes)
        (let [{:keys [views status]} @!state
              bricks? (= :bricks (:mode status))]
          (swap! !state update :walkers
                 (fn [walkers]
                   (vec (map-indexed
                          (fn [i w]
                            (let [view (get views i)]
                              (if (and (= (mod frame 4) (mod i 4))
                                       (not (and bricks? (:legs view))))
                                (let [[x z] (:pos w)]
                                  (m/sense-ground w (t/down-hits ground-meshes x z 40) (:ground cfg)))
                                w)))
                          walkers))))))
      (if (= :bricks (:mode (:status @!state)))
        (tick-bricks! dt frame extras)
        (tick-kinematic! dt extras))
      (swap! !state update :status assoc :detours (m/detours (:walkers @!state)))
      (hide-near-plates! h)
      (update-paths! (:paths @!state) (:walkers @!state) extras)
      (swap! !state update :frame inc))))

(defn walkers-root
  "The group every walker's anchor hangs under (\"pm-walkers\"), or nil
   before start!. It sits beside the estate plan's root, not inside it, so
   clicks raycast it separately (pm.core's pick-at)."
  []
  (:root @!state))

(defn set-dots!
  "No-op before start!. Redraws a walker's label only when its runs change.
   `asks-player` (pm.world's map of pending ask_player questions, keyed by
   agent name string, GDD §3.1) overrides whichever walker it names with
   the \"!\" instead of its ordinary crew dot. `call` (pm.core's :call, or
   nil) adds \" · on a call\" to the one walker on it."
  ([crew-state asks-player now] (set-dots! crew-state asks-player now {}))
  ([crew-state asks-player now dots] (set-dots! crew-state asks-player now dots nil))
  ([crew-state asks-player now dots call]
  (when (:started? @!state)
    (let [{:keys [walkers views colors]} @!state
          views' (mapv
                   (fn [w view]
                     (let [asked? (contains? asks-player (name (:agent w)))
                           d      (or (crew/ask-dot asked? colors)
                                      (get dots (:agent w))   ; e.g. the twin's thinking dot
                                      (crew/dot crew-state (:agent w) now colors))
                           runs   (-> (crew/label-runs d (crew/plate-name crew-state w call) now)
                                  (update 0 assoc :scale 1.4))]   ; the dot, bigger than the name
                       (if (not= runs (:runs view))
                         (do (t/set-label-runs! (:label view) runs)
                             (assoc view :runs runs))
                         view)))
                   walkers views)]
      (swap! !state assoc :views views')))))

(def say-max 64)   ; characters on the speech plate; the 💭 history keeps the whole line

(defn send-on-errand!
  "Sends the walker whose :agent is `agent` to `[x z]` (pm.motion/send-on-errand).
   No-op before start!, for an unknown agent, or for a spot the walker can't
   reach on its own side of the creek (pm.motion/reachable?); returns true
   when sent."
  [agent to]
  (when (:started? @!state)
    (let [i (first (keep-indexed (fn [i w] (when (= agent (:agent w)) i)) (:walkers @!state)))]
      (when (and i (m/reachable? (get-in @!state [:walkers i]) to))
        (swap! !state update-in [:walkers i] m/send-on-errand to)
        true))))

(defn errand-arrivals!
  "The agents that have just arrived at their errand's spot since the last
   call (each reported once): the caller says their words there."
  []
  (if-not (:started? @!state)
    []
    (let [ws (:walkers @!state)
          arrived (into [] (keep (fn [w] (when (and (m/errand-arrived? w) (not (:reported? (:errand w)))) (:agent w)))) ws)]
      (when (seq arrived)
        (swap! !state assoc :walkers
               (mapv (fn [w] (if (some #{(:agent w)} arrived) (assoc-in w [:errand :reported?] true) w)) ws)))
      arrived)))

(defn say-plate-text
  "The speech plate's text for `text`: nil/blank hides it; long lines are cut
   with an ellipsis so the plate's font stays readable."
  [text]
  (when (and (string? text) (not (str/blank? text)))
    (let [t (str/trim text)]
      (if (> (count t) say-max) (str (subs t 0 (dec say-max)) "…") t))))

(defn set-says!
  "No-op before start!. `says` is agent name string -> text (pm.world/says-now):
   each walker's speech plate shows its line, or hides when it has none.
   Redraws only when a walker's text changes."
  [says]
  (when (:started? @!state)
    (let [{:keys [walkers views]} @!state
          views' (mapv (fn [w view]
                         (let [t (say-plate-text (get says (name (:agent w))))]
                           (if (not= t (:said view))
                             (do (t/set-label-text! (:say view) t)
                                 (assoc view :said t))
                             view)))
                       walkers views)]
      (swap! !state assoc :views views'))))

(defn spots
  "Where each walker is now: [{:id :agent :name :pos [x y z]}], for the crew
   key's click-to-find. Empty before start!."
  []
  (if-not (:started? @!state)
    []
    (mapv (fn [w] {:id (:id w) :agent (:agent w) :name (:name w)
                   :pos (let [[x z] (:pos w)] [x (or (:y w) 0) z])})
          (:walkers @!state))))

(defn hud-segment []
  (m/hud-text (:status @!state)))

(defn status []
  (:status @!state))
