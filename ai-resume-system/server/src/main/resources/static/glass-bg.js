/* ============================================================
   glass-bg.js — 动态「玻璃花园」页面背景
   方法、着色器与背景图来自 github.com/Johnlzx/glass-garden
   （three.js / WebGL 交互玻璃实验）。
   这里只保留背景需要的部分：全屏折射玻璃、指针光照、自动光扫。
   不支持 WebGL 时自动隐藏，退回 styles.css 里的静态背景图。
   ============================================================ */
import * as THREE from './vendor/three.module.js';

const GARDEN_URL = new URL('./assets/garden-reconstructed.jpg', import.meta.url).href;

/* ---------- 可平铺的高度场：生成玻璃表面的法线贴图 ---------- */
function makeSurface(size = 1024) {
  const heights = new Float32Array(size * size);
  const hash = (x, y) => {
    let h = Math.imul(x + 137, 374761393) ^ Math.imul(y + 719, 668265263);
    h = Math.imul(h ^ (h >>> 13), 1274126177);
    return ((h ^ (h >>> 16)) >>> 0) / 4294967295;
  };
  const smooth = (t) => t * t * (3 - 2 * t);
  for (const [cells, amplitude] of [[64, .09], [128, .20], [256, .40], [512, .23], [1024, .08]]) {
    const grid = new Float32Array(cells * cells);
    for (let y = 0; y < cells; y++) for (let x = 0; x < cells; x++) grid[y * cells + x] = hash(x + cells, y);
    for (let y = 0; y < size; y++) {
      const gy = y / size * cells, iy = Math.floor(gy), fy = smooth(gy - iy);
      for (let x = 0; x < size; x++) {
        const gx = x / size * cells, ix = Math.floor(gx), fx = smooth(gx - ix);
        const a = grid[iy * cells + ix], b = grid[iy * cells + (ix + 1) % cells];
        const c = grid[((iy + 1) % cells) * cells + ix], d = grid[((iy + 1) % cells) * cells + (ix + 1) % cells];
        heights[y * size + x] += (a + (b - a) * fx + (c - a + (d - c - b + a) * fx) * fy) * amplitude;
      }
    }
  }
  const data = new Uint8Array(size * size * 4);
  for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) {
    const i = y * size + x;
    const dx = (heights[y * size + (x + 1) % size] - heights[y * size + (x + size - 1) % size]) * 3.2;
    const dy = (heights[((y + 1) % size) * size + x] - heights[((y + size - 1) % size) * size + x]) * 3.2;
    data[4 * i] = Math.max(0, Math.min(255, Math.round(128 + dx * 127)));
    data[4 * i + 1] = Math.max(0, Math.min(255, Math.round(128 + dy * 127)));
    data[4 * i + 2] = Math.round(heights[i] * 255);
    data[4 * i + 3] = 255;
  }
  const texture = new THREE.DataTexture(data, size, size, THREE.RGBAFormat);
  texture.wrapS = texture.wrapT = THREE.RepeatWrapping;
  texture.magFilter = texture.minFilter = THREE.LinearFilter;
  texture.needsUpdate = true;
  return texture;
}

/* ---------- 参考光照轨迹（Catmull–Rom 插值） ---------- */
const keys = [
  [0, .28, .72], [1, .16, .98], [2, .25, 1.02], [3, .65, 1.02],
  [4, .78, .77], [5, .70, .70], [6, .33, .69], [7, .20, .94], [7.55, .28, .72]
];
function referenceLight(time, target) {
  const t = ((time % 7.55) + 7.55) % 7.55;
  let i = 0; while (i < keys.length - 2 && keys[i + 1][0] < t) i++;
  const a = keys[i], b = keys[i + 1], p = keys[i === 0 ? keys.length - 2 : i - 1], n = keys[i + 2] || keys[1];
  const u = (t - a[0]) / (b[0] - a[0]);
  const cat = (k) => .5 * ((2 * a[k]) + (-p[k] + b[k]) * u + (2 * p[k] - 5 * a[k] + 4 * b[k] - n[k]) * u * u + (-p[k] + 3 * a[k] - 3 * b[k] + n[k]) * u * u * u);
  return target.set(cat(1), cat(2));
}

const vertexShader = /* glsl */`
varying vec2 vUv;
void main() { vUv=uv; gl_Position=vec4(position.xy,0.0,1.0); }
`;

const fragmentShader = /* glsl */`
precision highp float;
uniform sampler2D uGarden;
uniform sampler2D uSurface;
uniform vec2 uResolution;
uniform vec2 uLight;
uniform float uTime;
uniform float uRelief;
uniform float uDiffusion;
uniform float uLightPower;
uniform float uWire;
uniform float uMotion;
uniform float uPreset;
uniform float uImageAspect;
varying vec2 vUv;

vec2 imageUV(vec2 uv) {
  float aspect=uResolution.x/uResolution.y;
  vec2 fit=vec2(min(aspect/uImageAspect,1.0),min(uImageAspect/aspect,1.0));
  return (uv-.5)*fit+.5;
}
vec3 garden(vec2 uv, float blur) {
  vec2 pixel=1.0/uResolution;
  vec3 c=texture2D(uGarden,imageUV(uv)).rgb*.20;
  for(int i=0;i<12;i++) {
    float angle=float(i)*2.39996323;
    float radius=sqrt((float(i)+.5)/12.0)*blur;
    c+=texture2D(uGarden,imageUV(uv+vec2(cos(angle),sin(angle))*pixel*radius)).rgb*(.8/12.0);
  }
  return c;
}
void main() {
  vec2 uv=vUv;
  float shorter=min(uResolution.x,uResolution.y);
  vec2 ratio=uResolution/shorter;
  vec2 physical=uv*ratio;
  vec3 surf=texture2D(uSurface,physical*1.12).rgb;
  vec3 finer=texture2D(uSurface,physical*2.31+vec2(.23,.51)).rgb;
  vec2 normal=(surf.rg*2.0-1.0)*.82+(finer.rg*2.0-1.0)*.18;
  float relief=uRelief;
  float wire=uWire;
  float diffusion=uDiffusion;
  if(uPreset>0.5 && uPreset<1.5) wire=0.0;
  if(uPreset>1.5 && uPreset<2.5) {
    normal=vec2(sin(physical.x*520.0)*.55,normal.y*.15);
    wire=0.0;
  }
  if(uPreset>2.5) { relief*=.06; diffusion*=.08; wire=0.0; }
  normal*=relief;
  vec2 parallax=(uLight-vec2(.28,.76))*.012;
  vec2 movement=vec2(sin(uv.y*8.0+uTime*.35),cos(uv.x*7.0+uTime*.22))*.0012*uMotion;
  vec2 refracted=uv+normal*.021/ratio+parallax+movement;
  vec3 color=garden(refracted,1.0+diffusion*8.0);

  // Embedded wire mesh, in physical rather than stretched screen coordinates.
  vec2 gridUv=(physical+normal*.0007)*79.0;
  vec2 edge=abs(fract(gridUv-.5)-.5)/max(fwidth(gridUv),vec2(.001));
  float line=1.0-smoothstep(.05,.72,min(edge.x,edge.y));
  vec2 edge2=abs(fract(gridUv-.5+vec2(.055))-.5)/max(fwidth(gridUv),vec2(.001));
  float shadow=1.0-smoothstep(.05,.60,min(edge2.x,edge2.y));
  color*=1.0-shadow*wire*.32;
  color=mix(color,vec3(.77,.81,.71),line*wire*1.0);

  // The reflected softbox is evaluated with the microscopic glass normal.
  // This gives each pebble its own light/dark rim, not a noise overlay.
  vec2 delta=(uv-uLight)*ratio;
  vec2 bent=delta+normal*.29;
  float broad=exp(-dot(bent/vec2(.60,.70),bent/vec2(.60,.70))*2.0);
  float core=exp(-dot(bent/vec2(.30,.37),bent/vec2(.30,.37))*2.1);
  vec2 topDelta=(uv-(uLight+vec2(-.17,.30)))*ratio+normal*.18;
  float top=exp(-dot(topDelta/vec2(.45,.30),topDelta/vec2(.45,.30))*1.8);
  float fresnel=pow(clamp(length(normal)*1.4,0.0,1.0),2.0);
  float micro=(surf.b-.5)*.14*relief;
  vec3 microNormal=normalize(vec3(normal*1.7,1.0));
  vec3 halfVector=normalize(vec3(-delta*.55,1.0));
  float sparkle=pow(max(dot(microNormal,halfVector),0.0),14.0);
  float sheen=(broad*.54+core*.64+top*.46)*uLightPower*(.76+sparkle*.48);
  sheen+=fresnel*broad*.20*uLightPower;
  color=mix(color,vec3(.97,.974,.956),clamp(sheen,0.0,.95));
  color+=micro*(.15+broad*.70)*uLightPower;
  color+=(normal.x-normal.y)*.11*broad*uLightPower;
  float vignette=1.0-.10*dot((uv-.5)*vec2(1.0,.7),(uv-.5)*vec2(1.0,.7));
  color*=vignette;
  gl_FragColor=vec4(clamp(color,0.0,1.0),1.0);
}
`;

const defaults = { relief: .65, diffusion: .42, light: .78, wire: .40, motion: .40 };
/* 鼠标跟随时适当压暗反光，避免悬浮时软箱高光把整页提得过亮 */
const POINTER_LIGHT_SCALE = 0.55;

function init() {
  if (!document.body) return;
  const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');

  const layer = document.createElement('div');
  layer.className = 'glass-garden-bg';
  layer.setAttribute('aria-hidden', 'true');
  const canvas = document.createElement('canvas');
  canvas.className = 'glass-garden-canvas';
  layer.appendChild(canvas);
  document.body.insertBefore(layer, document.body.firstChild);

  let renderer, material, surface, texture, mesh;
  let elapsed = 0, last = 0, raf = 0, disposed = false, ready = false;
  let lightPower = defaults.light;
  const pointer = new THREE.Vector2(.5, .5);
  const light = new THREE.Vector2(.25, .74);
  const targetLight = new THREE.Vector2();
  let pointerActive = false;

  const scene = new THREE.Scene();
  const camera = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1);

  function shade(now) {
    if (disposed) return;
    const dt = Math.min((now - last) / 1000, .05);
    last = now;
    if (!reducedMotion.matches) elapsed += dt;
    if (pointerActive) {
      targetLight.set(pointer.x, 1 - pointer.y);
    } else {
      referenceLight(elapsed, targetLight);
    }
    light.lerp(targetLight, 1 - Math.exp(-dt * (pointerActive ? 18 : 5)));
    material.uniforms.uLight.value.copy(light);
    const targetPower = defaults.light * (pointerActive ? POINTER_LIGHT_SCALE : 1);
    lightPower += (targetPower - lightPower) * (1 - Math.exp(-dt * 6));
    material.uniforms.uLightPower.value = lightPower;
    material.uniforms.uTime.value = elapsed;
    renderer.render(scene, camera);
    raf = requestAnimationFrame(shade);
  }

  function resize() {
    if (!renderer) return;
    const width = innerWidth, height = innerHeight;
    renderer.setPixelRatio(Math.min(devicePixelRatio || 1, 1.75));
    renderer.setSize(width, height);
    material.uniforms.uResolution.value.set(width, height);
  }

  function pointerMove(e) {
    if (e.target instanceof Element && e.target.closest('button, input, select, textarea, dialog')) return;
    const rect = canvas.getBoundingClientRect();
    if (!rect.width || !rect.height) return;
    const x = (e.clientX - rect.left) / rect.width;
    const y = (e.clientY - rect.top) / rect.height;
    if (x < 0 || x > 1 || y < 0 || y > 1) return;
    pointer.set(x, y);
    pointerActive = true;
  }
  function pointerLeave(e) {
    if (e.pointerType === 'touch') return;
    if (!e.relatedTarget) pointerActive = false;
  }
  function visibility() {
    if (document.hidden) {
      cancelAnimationFrame(raf);
    } else if (ready) {
      last = performance.now();
      cancelAnimationFrame(raf);
      raf = requestAnimationFrame(shade);
    }
  }

  async function start() {
    renderer = new THREE.WebGLRenderer({
      canvas, antialias: false, alpha: false, powerPreference: 'high-performance'
    });
    renderer.outputColorSpace = THREE.LinearSRGBColorSpace;

    texture = await new THREE.TextureLoader().loadAsync(GARDEN_URL);
    texture.colorSpace = THREE.NoColorSpace;
    texture.minFilter = THREE.LinearMipmapLinearFilter;
    surface = makeSurface();

    material = new THREE.ShaderMaterial({
      vertexShader, fragmentShader, depthTest: false, depthWrite: false,
      uniforms: {
        uGarden: { value: texture },
        uSurface: { value: surface },
        uResolution: { value: new THREE.Vector2(innerWidth, innerHeight) },
        uLight: { value: light.clone() },
        uTime: { value: 0 },
        uRelief: { value: defaults.relief },
        uDiffusion: { value: defaults.diffusion },
        uLightPower: { value: defaults.light },
        uWire: { value: defaults.wire },
        uMotion: { value: defaults.motion },
        uPreset: { value: 0 },
        uImageAspect: { value: texture.image.width / texture.image.height }
      }
    });
    mesh = new THREE.Mesh(new THREE.PlaneGeometry(2, 2), material);
    scene.add(mesh);

    resize();
    renderer.render(scene, camera);
    layer.classList.add('is-ready');
    ready = true;

    window.addEventListener('pointermove', pointerMove, { passive: true });
    window.addEventListener('pointerdown', pointerMove, { passive: true });
    window.addEventListener('pointerout', pointerLeave);
    window.addEventListener('resize', resize);
    document.addEventListener('visibilitychange', visibility);
    canvas.addEventListener('webglcontextlost', (e) => {
      e.preventDefault();
      ready = false;
      cancelAnimationFrame(raf);
      layer.classList.remove('is-ready');
    });
    canvas.addEventListener('webglcontextrestored', () => {
      layer.classList.add('is-ready');
      ready = true;
      last = performance.now();
      raf = requestAnimationFrame(shade);
    });

    last = performance.now();
    raf = requestAnimationFrame(shade);
  }

  start().catch((error) => {
    console.warn('玻璃背景初始化失败，已回退静态背景：', error);
    disposed = true;
    cancelAnimationFrame(raf);
    layer.remove();
    texture?.dispose(); surface?.dispose(); material?.dispose();
    mesh?.geometry.dispose(); renderer?.dispose();
  });

  window.addEventListener('pagehide', (e) => {
    if (!e.persisted) {
      disposed = true;
      cancelAnimationFrame(raf);
    }
  }, { once: true });
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', init, { once: true });
} else {
  init();
}
