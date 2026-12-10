import { Component, ElementRef, Input, NgZone, OnChanges, OnDestroy, OnInit, SimpleChanges, ViewChild } from '@angular/core';
// Named imports, not `import * as THREE` -- the standard way to import
// three so esbuild's tree-shaking has a chance to drop unused parts of the
// library from this lazy chunk (RadarModule's), instead of guaranteeing the
// whole package is retained via one catch-all namespace import.
import {
  AmbientLight,
  BoxGeometry,
  BufferGeometry,
  CapsuleGeometry,
  CircleGeometry,
  Color,
  ConeGeometry,
  DirectionalLight,
  Group,
  Material,
  Mesh,
  MeshBasicMaterial,
  MeshStandardMaterial,
  Object3D,
  PerspectiveCamera,
  Scene,
  SphereGeometry,
  TorusGeometry,
  WebGLRenderer
} from 'three';

// Two purely DECORATIVE body-shape presets -- NOT derived from any real
// gender field. discovery-service's UserCardResponse has no gender field at
// all, and CLAUDE.md's own domain rule is explicit: "gender is never exposed
// in API responses to other users." Assigning a preset by `userId % 2` gives
// the radar visual variety (not every discovered user rendered as an
// identical clone) without claiming to represent that person's real gender --
// the distinction is a skirt-shaped lower body vs. separate legs, the same
// minimal, abstract convention restroom pictograms use. If a future ticket
// wants this to reflect a real attribute, closing that gap means deliberately
// changing the backend contract AND the privacy rule above -- a product
// decision, not a frontend styling change -- not quietly repurposing this
// preset index to mean something it doesn't.
type AvatarPreset = 'a' | 'b';

function presetFor(userId: number): AvatarPreset {
  return userId % 2 === 0 ? 'a' : 'b';
}

// Seeded pseudo-random number generator (mulberry32).
//
// The problem: we want every discovered user to look different, but the
// backend sends no appearance data, and Math.random() would give the same
// person a new face on every poll cycle -- the avatar would flicker into a
// stranger each refresh. Analogy: a dealer shuffling a deck gets a different
// order each time, but if you hand them the same "shuffle recipe" number, they
// always produce the identical order. A seeded PRNG is that recipe: same
// seed in, same sequence of "random" numbers out, every time, on every
// device. Seeded with the userId, the same person always renders the same
// look, and no server field is needed.
function mulberry32(seed: number): () => number {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// Palettes are plain data (Open/Closed, O): adding a color is one array
// entry, with no change to the drawing code. Skin tones span the full
// Fitzpatrick-style range on purpose, so the radar does not default to
// rendering everyone as one tone.
const SKIN_TONES = [0xffdfc4, 0xf5c9a6, 0xe0ac69, 0xc68642, 0x8d5524, 0x5c3a21] as const;
const HAIR_COLORS = [0x1c1917, 0x3b2314, 0x6a4a2f, 0x9a3412, 0xd6b370, 0x4338ca, 0x9d174d] as const;
const TOP_COLORS = [0xef4444, 0xf97316, 0xfacc15, 0x10b981, 0x06b6d4, 0x3b82f6, 0x8b5cf6, 0xec4899, 0xf8fafc] as const;
const BOTTOM_COLORS = [0x1e293b, 0x334155, 0xa68a64, 0x0f766e, 0x3730a3, 0x111827, 0x7f1d1d] as const;
const SHOE_COLORS = [0xffffff, 0x111827, 0xef4444, 0xfacc15, 0x38bdf8] as const;

interface AvatarLook {
  skin: number;
  hair: number;
  top: number;
  bottom: number;
  shoes: number;
  accent: number;
  longSleeves: boolean;
}

// Decorative only, like AvatarPreset above: appearance is derived from the
// userId seed, NOT from anything the person chose or the server knows. It is
// a visual-variety device, not a representation of that user. If real,
// user-chosen avatars are wanted later, the right route is a profile field
// the user sets themselves, not inferring a look from any other attribute.
function lookFor(userId: number): AvatarLook {
  // Multiplying by a large odd constant spreads consecutive ids (1, 2, 3...)
  // far apart in seed space, so neighbouring users don't get near-identical
  // looks.
  const rand = mulberry32(Math.imul(userId + 1, 0x9e3779b1));
  const pick = <T>(list: readonly T[]): T => list[Math.floor(rand() * list.length)];

  const top = pick(TOP_COLORS);
  // Accent must differ from the top, or the belt vanishes into the shirt.
  const accent = pick(TOP_COLORS.filter(color => color !== top));
  return {
    skin: pick(SKIN_TONES),
    hair: pick(HAIR_COLORS),
    top,
    bottom: pick(BOTTOM_COLORS),
    shoes: pick(SHOE_COLORS),
    accent,
    longSleeves: rand() < 0.4
  };
}

const WAVE_DURATION_MS = 1300;
// Resting arm angle (radians) away from a dead-straight vertical drop -- see
// buildFigure's leftArmPivot/rightArmPivot setup and updateWave below.
const IDLE_ARM_TILT_Z = 0.12;

// Single Responsibility (S): this component only knows how to render one
// small standing figure into its own canvas and wave once on appear -- it
// has no idea it's sitting on a radar dot, inside a *ngFor, or what
// "discovery" even means. RadarComponent's template is the only thing that
// wires a user id to a position on screen.
//
// One Three.js scene/renderer PER instance (not a single shared canvas for
// every discovered user) -- deliberately simple for a realistic discovered-
// user count (a handful of nearby people, not hundreds), which keeps
// positioning, click-through, and this component's own lifecycle exactly as
// simple as any other *ngFor'd Angular component instead of needing manual
// screen-to-3D projection math. See ngOnDestroy for why that simplicity
// still requires explicit WebGL cleanup.
@Component({
  selector: 'app-user-avatar-3d',
  templateUrl: './user-avatar-3d.component.html',
  styleUrl: './user-avatar-3d.component.css',
  // Angular 19 defaults new components to standalone: true. This project is
  // module-based only (no standalone components, per project-wide Angular
  // rule), so that default must be overridden explicitly on every
  // hand-written component.
  standalone: false
})
export class UserAvatar3dComponent implements OnInit, OnChanges, OnDestroy {
  @Input() userId = 0;

  @ViewChild('canvas', { static: true }) private readonly canvasRef!: ElementRef<HTMLCanvasElement>;

  private renderer: WebGLRenderer | null = null;
  private scene: Scene | null = null;
  private camera: PerspectiveCamera | null = null;
  private rightArmPivot: Object3D | null = null;
  private readonly disposables: Array<BufferGeometry | Material> = [];

  private animationFrameId: number | null = null;
  private waveStartedAt = 0;

  constructor(private readonly ngZone: NgZone) {}

  ngOnInit(): void {
    this.buildScene();
    this.playWave();
  }

  ngOnChanges(changes: SimpleChanges): void {
    // Guard clause: only userId changing (a different person now occupies
    // this *ngFor slot, via trackByUserId) warrants rebuilding the figure --
    // re-running this for every unrelated change-detection pass would churn
    // through WebGL resources for nothing.
    if (!changes['userId'] || changes['userId'].isFirstChange()) {
      return;
    }
    this.disposeScene();
    this.buildScene();
    this.playWave();
  }

  ngOnDestroy(): void {
    this.stopAnimationLoop();
    this.disposeScene();
  }

  private buildScene(): void {
    const canvas = this.canvasRef.nativeElement;
    const size = canvas.clientWidth || 56;

    const scene = new Scene();
    const camera = new PerspectiveCamera(36, 1, 0.1, 10);
    // A slight three-quarter angle (not dead-on from the front) -- a camera
    // looking straight at a figure's front reads as comparatively flat even
    // in a real 3D scene, since none of the depth along the view axis is
    // visible. Looking from slightly above and to the side is what actually
    // sells "this is a 3D object," the same reason product renders and game
    // character-select screens almost never use a perfectly front-on camera.
    // Framed with real margin above the head and below the feet (full figure
    // top-to-bottom is roughly y=0 to y=1.8) -- the previous, tighter framing
    // cropped the legs out of frame entirely, which read as a floating
    // half-figure/bust rather than something actually standing.
    camera.position.set(1.1, 1.6, 3.4);
    camera.lookAt(0, 0.85, 0);

    // alpha: true -- the canvas stays transparent so it blends directly into
    // the radar's own background instead of painting an opaque square;
    // RadarComponent's .dot-pulse ring (a separate, sibling element) is the
    // only decoration left around the figure now -- see radar.component.css
    // for the "no circular platform behind the avatar" change this pairs
    // with.
    const renderer = new WebGLRenderer({ canvas, alpha: true, antialias: true });
    renderer.setSize(size, size, false);
    renderer.setPixelRatio(Math.min(window.devicePixelRatio, 2));

    scene.add(new AmbientLight(0xffffff, 0.7));
    const keyLight = new DirectionalLight(0xffffff, 0.95);
    keyLight.position.set(1.4, 2.2, 1.8);
    scene.add(keyLight);
    // A dim fill light from the opposite side -- without it, the side of the
    // figure away from keyLight falls to near-black, which at this small a
    // render size reads as "a flat dark shape" rather than a lit 3D body.
    const fillLight = new DirectionalLight(0xffffff, 0.3);
    fillLight.position.set(-1.5, 1, -1);
    scene.add(fillLight);

    const figure = this.buildFigure(presetFor(this.userId), lookFor(this.userId));
    scene.add(figure);

    this.scene = scene;
    this.camera = camera;
    this.renderer = renderer;
    renderer.render(scene, camera);
  }

  // Builds one small standing humanoid from primitive geometries -- boxes/
  // capsules/cones/spheres, nothing downloaded or pre-modeled (see the
  // "procedural, not a downloaded asset" decision this ticket was scoped
  // to). Skin tone, hair, outfit colors and sleeve length all come from the
  // seeded AvatarLook, so every discovered user is visibly a different
  // person. Grouped with a shoulder pivot for the right arm specifically, so
  // the wave animation can rotate just that pivot rather than reaching into
  // the mesh.
  private buildFigure(preset: AvatarPreset, look: AvatarLook): Group {
    const isPresetB = preset === 'b';
    const group = new Group();

    // metalness: 0 on every body material, explicitly -- MeshStandardMaterial
    // defaults to metalness 0.5, which under a single directional light
    // produces the shiny, chrome-like highlight that reads as "a robot":
    // metal reflects its environment in hard specular highlights, skin/fabric
    // scatter light softly. A fully matte material is what any stylized/toy-
    // like character render uses instead.
    const matte = (color: number, roughness = 0.8): MeshStandardMaterial =>
      this.track(new MeshStandardMaterial({ color, roughness, metalness: 0 }));

    const skinMaterial = matte(look.skin, 0.7);
    const topMaterial = matte(look.top);
    const bottomMaterial = matte(look.bottom);
    const shoeMaterial = matte(look.shoes, 0.6);
    const accentMaterial = matte(look.accent, 0.6);
    const hairMaterial = matte(look.hair, 0.85);

    // Derived tints, computed from the skin color instead of hand-picked per
    // tone -- a nose needs to be a touch darker and cheeks a touch warmer
    // than the face on EVERY skin tone, which a fixed pink/brown would get
    // wrong on either the lightest or the darkest end of the palette.
    const skinColor = new Color(look.skin);
    const noseMaterial = matte(skinColor.clone().multiplyScalar(0.9).getHex(), 0.7);
    const cheekMaterial = matte(skinColor.clone().lerp(new Color(0xe11d48), 0.3).getHex(), 0.8);

    // MeshBasicMaterial ignores lights -- right for the tiny features (pupils,
    // eye highlights, mouth) that should stay crisp and readable at 56px
    // rather than going muddy in shadow.
    const pupilMaterial = this.track(new MeshBasicMaterial({ color: 0x1c1917 }));
    const scleraMaterial = this.track(new MeshBasicMaterial({ color: 0xffffff }));
    const mouthMaterial = this.track(new MeshBasicMaterial({ color: 0x9f1239 }));

    // Segment counts well above the geometric minimum -- a visibly faceted,
    // low-poly surface is a strong "mechanical" cue; a smoothly curved one
    // reads as organic even though it's still a simple primitive underneath.
    const head = new Mesh(this.track(new SphereGeometry(0.25, 32, 32)), skinMaterial);
    head.position.y = 1.54;
    // Slightly taller than wide -- a perfectly round head is a ball; a
    // gently ovoid one reads as a face.
    head.scale.set(0.97, 1.04, 1);
    group.add(head);

    // Ears -- flattened spheres on the sides, mostly buried in the head so
    // only a rounded bump shows.
    const earGeometry = this.track(new SphereGeometry(0.05, 12, 12));
    for (const side of [-1, 1]) {
      const ear = new Mesh(earGeometry, skinMaterial);
      ear.scale.set(0.45, 1, 0.8);
      ear.position.set(side * 0.243, 1.535, 0);
      group.add(ear);
    }

    // Eyes built in three layers (white, iris, highlight), each nudged a
    // hair further forward than the last so they never z-fight. A single
    // flat dot is the classic "droid" eye; the white-of-the-eye plus a bright
    // catch-light is what makes a face look alive instead of painted on.
    const scleraGeometry = this.track(new SphereGeometry(0.04, 16, 16));
    const irisGeometry = this.track(new SphereGeometry(0.026, 14, 14));
    const glintGeometry = this.track(new SphereGeometry(0.009, 8, 8));
    for (const side of [-1, 1]) {
      const x = side * 0.095;
      const sclera = new Mesh(scleraGeometry, scleraMaterial);
      sclera.scale.set(1, 1.1, 0.5);
      sclera.position.set(x, 1.57, 0.216);
      group.add(sclera);
      const iris = new Mesh(irisGeometry, pupilMaterial);
      iris.scale.set(1, 1.1, 0.6);
      iris.position.set(x, 1.57, 0.231);
      group.add(iris);
      const glint = new Mesh(glintGeometry, scleraMaterial);
      glint.position.set(x + 0.01, 1.58, 0.243);
      group.add(glint);

      // Eyebrows in the hair color (not a separate black line) with the
      // inner end tilted up a few degrees -- a flat brow reads neutral/stern,
      // a slight upward inner tilt reads friendly.
      const brow = new Mesh(this.track(new BoxGeometry(0.085, 0.02, 0.02)), hairMaterial);
      brow.position.set(x, 1.628, 0.208);
      brow.rotation.z = side * -0.1;
      group.add(brow);

      // Cheek blush -- a flattened sphere slightly warmer than the skin.
      const cheek = new Mesh(this.track(new SphereGeometry(0.04, 12, 12)), cheekMaterial);
      cheek.scale.set(1.2, 0.8, 0.3);
      cheek.position.set(side * 0.145, 1.502, 0.197);
      group.add(cheek);
    }

    const nose = new Mesh(this.track(new SphereGeometry(0.03, 14, 14)), noseMaterial);
    nose.scale.set(0.9, 1, 0.9);
    nose.position.set(0, 1.525, 0.242);
    group.add(nose);

    // A smile: the top half of a torus (a ring), flipped upside-down so the
    // arc dips in the middle. One thin curved line does more for "friendly
    // face" than any flat box mouth can.
    const smile = new Mesh(this.track(new TorusGeometry(0.048, 0.01, 8, 24, Math.PI)), mouthMaterial);
    smile.rotation.z = Math.PI;
    smile.position.set(0, 1.5, 0.232);
    group.add(smile);

    // Hair cap sits on the crown only (theta limited so the hairline lands
    // above the eyebrows). An earlier, deeper cap wrapped past the head's
    // equator and covered the eyes entirely -- the face is the whole point.
    const cap = new Mesh(
      this.track(new SphereGeometry(0.266, 28, 20, 0, Math.PI * 2, 0, Math.PI * 0.37)),
      hairMaterial
    );
    cap.position.y = 1.545;
    group.add(cap);

    if (isPresetB) {
      // Longer cut: an ellipsoid behind the head falling toward the
      // shoulders. Its front edge stays well behind the face plane (z < 0.15),
      // so it frames the face instead of covering it.
      const back = new Mesh(this.track(new SphereGeometry(0.27, 24, 18)), hairMaterial);
      back.scale.set(1, 1.3, 0.8);
      back.position.set(0, 1.42, -0.07);
      group.add(back);
    }

    // No separate neck cylinder -- a distinct, straight-edged cylindrical
    // "joint" between two rounded shapes is exactly the kind of hard
    // mechanical seam that reads as robotic. Overlapping the head directly
    // into the torso's top blends the two into one continuous silhouette.
    const torso = new Mesh(this.track(new CapsuleGeometry(0.25, 0.46, 8, 16)), topMaterial);
    torso.position.y = 1.03;
    group.add(torso);

    // Belt / sash in a contrasting accent color -- splits the outfit into
    // two clearly different colored blocks (top vs bottom) plus one accent,
    // the basic three-color rule most stylized outfits follow.
    const belt = new Mesh(this.track(new TorusGeometry(0.254, 0.022, 10, 32)), accentMaterial);
    belt.rotation.x = Math.PI / 2;
    belt.position.y = 0.82;
    group.add(belt);

    // Small rounded shoulder joints -- without these, each arm capsule meets
    // the torso in a visible hard seam; a sphere the same radius as the arm,
    // centered on the shoulder pivot, fills that seam into a smooth curve.
    const shoulderGeometry = this.track(new SphereGeometry(0.1, 16, 16));
    for (const side of [-1, 1]) {
      const shoulder = new Mesh(shoulderGeometry, topMaterial);
      shoulder.position.set(side * 0.3, 1.24, 0);
      group.add(shoulder);
    }

    // Preset 'b': a cone-shaped lower body (skirt silhouette) over short bare
    // legs. Preset 'a': two separate trouser legs. Both end in rounded
    // sneakers (a squashed SPHERE, not a box -- a flat-faced cube reads as
    // "machine part" rather than "foot"). See this file's header comment --
    // the shape difference is decorative, not real-data-derived.
    const footGeometry = this.track(new SphereGeometry(0.085, 14, 14));
    if (isPresetB) {
      const skirt = new Mesh(this.track(new ConeGeometry(0.33, 0.48, 24)), bottomMaterial);
      skirt.position.y = 0.47;
      group.add(skirt);

      const legGeometry = this.track(new CapsuleGeometry(0.055, 0.2, 6, 12));
      for (const side of [-1, 1]) {
        const leg = new Mesh(legGeometry, skinMaterial);
        leg.position.set(side * 0.1, 0.17, 0);
        group.add(leg);
      }
    } else {
      const legGeometry = this.track(new CapsuleGeometry(0.095, 0.42, 8, 16));
      // Hip joints -- same reasoning as the shoulder spheres above, blending
      // the leg-into-torso seam.
      const hipGeometry = this.track(new SphereGeometry(0.1, 16, 16));
      for (const side of [-1, 1]) {
        const leg = new Mesh(legGeometry, bottomMaterial);
        leg.position.set(side * 0.13, 0.43, 0);
        group.add(leg);
        const hip = new Mesh(hipGeometry, bottomMaterial);
        hip.position.set(side * 0.13, 0.72, 0);
        group.add(hip);
      }
    }
    for (const side of [-1, 1]) {
      const foot = new Mesh(footGeometry, shoeMaterial);
      foot.scale.set(1, 0.55, 1.4);
      foot.position.set(side * (isPresetB ? 0.1 : 0.13), 0.05, 0.05);
      group.add(foot);
    }

    // Bare forearms with short sleeves, or full sleeves, chosen per person
    // by the seed. The arm capsule is skin-colored and a shorter capsule in
    // the top color is layered over its upper part to read as a sleeve --
    // composition (one more child mesh) instead of a second arm model.
    const armMaterial = look.longSleeves ? topMaterial : skinMaterial;
    const armGeometry = this.track(new CapsuleGeometry(0.08, 0.36, 8, 16));
    const sleeveGeometry = this.track(new CapsuleGeometry(0.088, 0.1, 8, 16));
    const handGeometry = this.track(new SphereGeometry(0.085, 14, 14));

    const buildArmPivot = (side: -1 | 1): Group => {
      const pivot = new Group();
      pivot.position.set(side * 0.3, 1.24, 0);
      // A small resting tilt, not a perfectly straight vertical drop -- arms
      // held dead straight down at the sides is a "soldier at attention"/
      // mannequin pose; a slight outward angle reads as a relaxed stance.
      // IDLE_ARM_TILT_Z is reused in updateWave for the waving arm's rest.
      pivot.rotation.z = side * IDLE_ARM_TILT_Z;
      const arm = new Mesh(armGeometry, armMaterial);
      arm.position.y = -0.19;
      pivot.add(arm);
      if (!look.longSleeves) {
        const sleeve = new Mesh(sleeveGeometry, topMaterial);
        sleeve.position.y = -0.02;
        pivot.add(sleeve);
      }
      const hand = new Mesh(handGeometry, skinMaterial);
      hand.position.y = -0.4;
      pivot.add(hand);
      return pivot;
    };

    group.add(buildArmPivot(-1));

    // The arm that waves -- rotated by playWave()/updateWave() below, not
    // posed here. Positioned at the shoulder (not the arm's own center) so
    // rotating this pivot swings the whole arm like a real shoulder joint,
    // the same hierarchical-transform idea any skeletal rig uses, just with
    // one bone instead of a full skeleton.
    const rightArmPivot = buildArmPivot(1);
    group.add(rightArmPivot);
    this.rightArmPivot = rightArmPivot;

    // A soft contact shadow directly beneath the figure's own feet -- a
    // real (if simple) 3D grounding cue that lives IN the scene, not a flat
    // CSS ring wrapped around the whole dot.
    const shadow = new Mesh(
      this.track(new CircleGeometry(0.34, 24)),
      this.track(new MeshBasicMaterial({ color: 0x000000, transparent: true, opacity: 0.28 }))
    );
    shadow.rotation.x = -Math.PI / 2;
    shadow.position.y = 0.01;
    group.add(shadow);

    return group;
  }

  // Plays once when the figure first appears (component creation = the
  // moment this discovered user's dot first renders on the radar --
  // satisfies "wave when we open scan") and then stops for good -- a
  // continuous per-frame render loop for every discovered user on screen
  // would mean N simultaneous requestAnimationFrame loops for N people
  // nearby, which is wasteful for an animation that only needs to run once.
  // "Render on demand" (render only when something actually changed, then
  // stop) rather than "render every frame forever" is the standard Three.js
  // performance pattern for a scene that isn't a continuously-moving game.
  private playWave(): void {
    this.waveStartedAt = performance.now();
    // requestAnimationFrame runs on every repaint -- outside Angular's zone
    // for the same reason AmbientBackgroundComponent's mousemove listener
    // is: this loop drives WebGL rendering directly, Angular's template
    // binds nothing from it, so a change-detection pass on every frame would
    // be pure overhead.
    this.ngZone.runOutsideAngular(() => {
      const tick = (): void => {
        const elapsed = performance.now() - this.waveStartedAt;
        this.updateWave(elapsed);
        this.renderFrame();
        if (elapsed < WAVE_DURATION_MS) {
          this.animationFrameId = requestAnimationFrame(tick);
        } else {
          this.animationFrameId = null;
        }
      };
      this.animationFrameId = requestAnimationFrame(tick);
    });
  }

  private updateWave(elapsedMs: number): void {
    const pivot = this.rightArmPivot;
    if (!pivot) {
      return;
    }
    const progress = Math.min(elapsedMs / WAVE_DURATION_MS, 1);
    // Ramp the arm up over the first 20% of the duration, hold it raised
    // while it swings side to side through the middle, then ramp back down
    // over the last 20% -- a simple sine-driven swing rather than a full
    // keyframe/AnimationMixer setup, which this one-bone, one-shot gesture
    // doesn't need.
    const raisedAmount = Math.min(progress / 0.2, (1 - progress) / 0.2, 1);
    const swing = Math.sin(elapsedMs / 90) * 0.35;
    // Interpolates from the relaxed IDLE_ARM_TILT_Z rest pose up to the
    // raised wave angle and back, rather than from/to a hard 0 -- so the arm
    // settles into the same natural-looking rest position both before the
    // wave starts and after it ends.
    pivot.rotation.z = IDLE_ARM_TILT_Z + (-(1.9 + swing) - IDLE_ARM_TILT_Z) * raisedAmount;
  }

  private renderFrame(): void {
    if (this.renderer && this.scene && this.camera) {
      this.renderer.render(this.scene, this.camera);
    }
  }

  private stopAnimationLoop(): void {
    if (this.animationFrameId !== null) {
      cancelAnimationFrame(this.animationFrameId);
      this.animationFrameId = null;
    }
  }

  private track<T extends BufferGeometry | Material>(resource: T): T {
    this.disposables.push(resource);
    return resource;
  }

  // Unlike regular JS objects, WebGL geometries/materials/the renderer's own
  // GL context are NOT reclaimed by garbage collection just because nothing
  // references them anymore -- each holds a real GPU-side resource that
  // stays allocated until .dispose() is called explicitly. With several
  // discovered-user dots appearing and disappearing as /scan/nearby's poll
  // cycles (RadarComponent's beginPolling), skipping this would leak one
  // real WebGL context + its buffers per removed dot for the rest of the
  // tab's life -- the same "don't leak" discipline UserCardComponent's own
  // blob-URL cleanup already follows, just for a different resource type.
  private disposeScene(): void {
    this.stopAnimationLoop();
    for (const resource of this.disposables) {
      resource.dispose();
    }
    this.disposables.length = 0;
    this.renderer?.dispose();
    this.renderer = null;
    this.scene = null;
    this.camera = null;
    this.rightArmPivot = null;
  }
}
