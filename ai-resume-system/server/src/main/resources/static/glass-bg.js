/* ============================================================
   glass-bg.js — 动态「玻璃花园」页面背景
   方法、着色器与背景图来自 github.com/Johnlzx/glass-garden
   （three.js / WebGL 交互玻璃实验）。
   这里只保留背景需要的部分：全屏折射玻璃、指针光照、自动光扫。
   不支持 WebGL 时自动隐藏，退回 styles.css 里的静态背景图。
   ============================================================ */
import * as THREE from './vendor/three.module.js'; // 引入本地 three.js 模块，避免依赖外网 CDN

// 背景图地址：用 import.meta.url 解析，保证部署在子路径下也能取到
const GARDEN_URL = new URL('./assets/garden-reconstructed.jpg', import.meta.url).href;

/* ---------- 可平铺的高度场：生成玻璃表面的法线贴图 ---------- */
// 生成一张 size×size 的程序化纹理：RG 通道存法线，B 通道存原始高度
function makeSurface(size = 1024) {
  const heights = new Float32Array(size * size); // 累加各倍频噪声后的高度场
  // 整数哈希：把坐标打散成 0~1 的伪随机数，保证同一坐标每次结果一致（无随机种子）
  const hash = (x, y) => {
    let h = Math.imul(x + 137, 374761393) ^ Math.imul(y + 719, 668265263); // 两个大质数乘法后异或，打散规律性
    h = Math.imul(h ^ (h >>> 13), 1274126177); // 再混一轮，提升低位随机性
    return ((h ^ (h >>> 16)) >>> 0) / 4294967295; // 转无符号并归一化到 [0,1]
  };
  // 平滑插值曲线 3t²-2t³：让格点之间过渡连续，避免出现方块边界
  const smooth = (t) => t * t * (3 - 2 * t);
  // 五个倍频：频率越高振幅越小，叠加后得到既有大起伏又有细颗粒的表面
  for (const [cells, amplitude] of [[64, .09], [128, .20], [256, .40], [512, .23], [1024, .08]]) {
    const grid = new Float32Array(cells * cells); // 该倍频的格点随机值
    for (let y = 0; y < cells; y++) for (let x = 0; x < cells; x++) grid[y * cells + x] = hash(x + cells, y); // 填满格点（x 加 cells 让不同倍频取到不同值）
    for (let y = 0; y < size; y++) {
      const gy = y / size * cells, iy = Math.floor(gy), fy = smooth(gy - iy); // 映射到格点坐标并取行内插值权重
      for (let x = 0; x < size; x++) {
        const gx = x / size * cells, ix = Math.floor(gx), fx = smooth(gx - ix); // 列方向同理
        const a = grid[iy * cells + ix], b = grid[iy * cells + (ix + 1) % cells]; // 左上、右上格点（取模实现平铺）
        const c = grid[((iy + 1) % cells) * cells + ix], d = grid[((iy + 1) % cells) * cells + (ix + 1) % cells]; // 左下、右下格点
        heights[y * size + x] += (a + (b - a) * fx + (c - a + (d - c - b + a) * fx) * fy) * amplitude; // 双线性插值后按振幅累加
      }
    }
  }
  const data = new Uint8Array(size * size * 4); // RGBA 像素缓冲
  for (let y = 0; y < size; y++) for (let x = 0; x < size; x++) {
    const i = y * size + x; // 当前像素在高度场中的下标
    const dx = (heights[y * size + (x + 1) % size] - heights[y * size + (x + size - 1) % size]) * 3.2; // 水平方向的中心差分求梯度
    const dy = (heights[((y + 1) % size) * size + x] - heights[((y + size - 1) % size) * size + x]) * 3.2; // 垂直方向的中心差分
    data[4 * i] = Math.max(0, Math.min(255, Math.round(128 + dx * 127))); // 梯度编码进 R 通道，128 表示零梯度
    data[4 * i + 1] = Math.max(0, Math.min(255, Math.round(128 + dy * 127))); // 梯度编码进 G 通道
    data[4 * i + 2] = Math.round(heights[i] * 255); // 原始高度编码进 B 通道，供高光细节使用
    data[4 * i + 3] = 255; // 不透明
  }
  const texture = new THREE.DataTexture(data, size, size, THREE.RGBAFormat); // 包装成 three 纹理
  texture.wrapS = texture.wrapT = THREE.RepeatWrapping; // 平铺模式：超出范围时循环取样
  texture.magFilter = texture.minFilter = THREE.LinearFilter; // 线性过滤，放大缩小时都平滑
  texture.needsUpdate = true; // 标记需要上传到 GPU
  return texture; // 返回可直接给着色器使用的纹理
}

/* ---------- 参考光照轨迹（Catmull–Rom 插值） ---------- */
// 关键点：[时间秒, 归一化 x, 归一化 y]，最后一点回到起点形成闭环
const keys = [
  [0, .28, .72], [1, .16, .98], [2, .25, 1.02], [3, .65, 1.02],
  [4, .78, .77], [5, .70, .70], [6, .33, .69], [7, .20, .94], [7.55, .28, .72]
];
// 按时间取光点位置，写入 target；7.55 秒为一个循环
function referenceLight(time, target) {
  const t = ((time % 7.55) + 7.55) % 7.55; // 取模并处理负数，得到周期内的时间
  let i = 0; while (i < keys.length - 2 && keys[i + 1][0] < t) i++; // 定位 t 落在哪两个关键点之间
  const a = keys[i], b = keys[i + 1], p = keys[i === 0 ? keys.length - 2 : i - 1], n = keys[i + 2] || keys[1]; // 取前后各一点用于插值；首尾用循环相邻点
  const u = (t - a[0]) / (b[0] - a[0]); // 区间内的归一化位置
  // Catmull–Rom 三次插值公式：保证曲线经过关键点且切线连续
  const cat = (k) => .5 * ((2 * a[k]) + (-p[k] + b[k]) * u + (2 * p[k] - 5 * a[k] + 4 * b[k] - n[k]) * u * u + (-p[k] + 3 * a[k] - 3 * b[k] + n[k]) * u * u * u);
  return target.set(cat(1), cat(2)); // 第 1、2 个分量分别是 x 与 y
}

// 顶点着色器：全屏矩形直接铺满裁剪空间，不做任何矩阵变换，只把 uv 传给片元着色器
const vertexShader = /* glsl */`
varying vec2 vUv;
void main() { vUv=uv; gl_Position=vec4(position.xy,0.0,1.0); }
`;

// 片元着色器：折射取样背景图 + 玻璃法线扰动 + 软箱反光 + 网格线 + 暗角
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

// 各项效果的默认强度：浮雕、扩散、光照、网格线、呼吸位移
const defaults = { relief: .65, diffusion: .42, light: .78, wire: .40, motion: .40 };
/* 鼠标跟随时适当压暗反光，避免悬浮时软箱高光把整页提得过亮 */
const POINTER_LIGHT_SCALE = 0.55; // 指针跟随状态下的光照倍率

// 入口：搭场景、载资源、起渲染循环
function init() {
  if (!document.body) return; // body 还没解析出来时直接放弃
  const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)'); // 尊重系统「减少动态效果」设置

  const layer = document.createElement('div'); // 背景层容器
  layer.className = 'glass-garden-bg';
  layer.setAttribute('aria-hidden', 'true'); // 纯装饰，读屏器忽略
  const canvas = document.createElement('canvas'); // WebGL 画布
  canvas.className = 'glass-garden-canvas';
  layer.appendChild(canvas);
  document.body.insertBefore(layer, document.body.firstChild); // 插到最前面，保证在内容之下

  let renderer, material, surface, texture, mesh; // three 相关对象，start() 里赋值
  let elapsed = 0, last = 0, raf = 0, disposed = false, ready = false; // 动画时间、上一帧时间、帧句柄、销毁标记、就绪标记
  let lightPower = defaults.light; // 当前光照强度，用于平滑过渡
  const pointer = new THREE.Vector2(.5, .5); // 指针位置（左上角为 0,0）
  const light = new THREE.Vector2(.25, .74); // 光点当前位置
  const targetLight = new THREE.Vector2(); // 光点目标位置
  let pointerActive = false; // 指针是否在画面内

  const scene = new THREE.Scene(); // 场景
  const camera = new THREE.OrthographicCamera(-1, 1, 1, -1, 0, 1); // 正交相机，配合全屏矩形刚好覆盖 [-1,1]

  // 每帧回调：更新光点、时间并渲染
  function shade(now) {
    if (disposed) return; // 已销毁则停止
    const dt = Math.min((now - last) / 1000, .05); // 帧间隔转秒，并封顶 50ms 防止切回标签页时跳变
    last = now; // 记录本帧时间
    if (!reducedMotion.matches) elapsed += dt; // 需要减少动效时冻结时间，画面保持静止
    if (pointerActive) {
      targetLight.set(pointer.x, 1 - pointer.y); // 指针坐标转成着色器坐标系（y 轴向上）
    } else {
      referenceLight(elapsed, targetLight); // 否则沿预设轨迹自动扫光
    }
    light.lerp(targetLight, 1 - Math.exp(-dt * (pointerActive ? 18 : 5))); // 指数平滑跟随，指针模式更快
    material.uniforms.uLight.value.copy(light); // 传给着色器
    const targetPower = defaults.light * (pointerActive ? POINTER_LIGHT_SCALE : 1); // 指针模式压暗
    lightPower += (targetPower - lightPower) * (1 - Math.exp(-dt * 6)); // 同样做平滑过渡
    material.uniforms.uLightPower.value = lightPower;
    material.uniforms.uTime.value = elapsed; // 传给着色器驱动细微流动
    renderer.render(scene, camera); // 渲染一帧
    raf = requestAnimationFrame(shade); // 排下一帧
  }

  // 尺寸变化：同步渲染尺寸与分辨率 uniform
  function resize() {
    if (!renderer) return; // 还没初始化完
    const width = innerWidth, height = innerHeight; // 视口尺寸
    renderer.setPixelRatio(Math.min(devicePixelRatio || 1, 1.75)); // 高分屏最多按 1.75 倍渲染，兼顾清晰度与性能
    renderer.setSize(width, height);
    material.uniforms.uResolution.value.set(width, height); // 着色器里用分辨率算像素步长与宽高比
  }

  // 指针移动：把坐标换算成画布内的 0~1 归一化位置
  function pointerMove(e) {
    if (e.target instanceof Element && e.target.closest('button, input, select, textarea, dialog')) return; // 交互控件上不抢光效，避免干扰操作
    const rect = canvas.getBoundingClientRect();
    if (!rect.width || !rect.height) return; // 画布不可见时忽略
    const x = (e.clientX - rect.left) / rect.width; // 归一化 x
    const y = (e.clientY - rect.top) / rect.height; // 归一化 y
    if (x < 0 || x > 1 || y < 0 || y > 1) return; // 超出画布范围不处理
    pointer.set(x, y);
    pointerActive = true; // 进入指针跟随模式
  }
  // 指针离开：触摸设备不做处理（否则点一下光效就停），鼠标离开窗口时恢复自动轨迹
  function pointerLeave(e) {
    if (e.pointerType === 'touch') return;
    if (!e.relatedTarget) pointerActive = false;
  }
  // 页面隐藏时暂停渲染，回到前台再恢复，省电
  function visibility() {
    if (document.hidden) {
      cancelAnimationFrame(raf); // 后台标签页停掉动画
    } else if (ready) {
      last = performance.now(); // 重置时间基准，避免 dt 过大
      cancelAnimationFrame(raf);
      raf = requestAnimationFrame(shade);
    }
  }

  // 真正的初始化：创建渲染器、加载纹理、编译着色器、绑定事件
  async function start() {
    renderer = new THREE.WebGLRenderer({
      canvas, antialias: false, alpha: false, powerPreference: 'high-performance' // 关掉抗锯齿换性能，背景层不需要透明度
    });
    renderer.outputColorSpace = THREE.LinearSRGBColorSpace; // 纹理本身已是显示用色彩，不再做转换

    texture = await new THREE.TextureLoader().loadAsync(GARDEN_URL); // 等背景图加载完再继续
    texture.colorSpace = THREE.NoColorSpace; // 背景图按原始数值取样，避免二次 gamma
    texture.minFilter = THREE.LinearMipmapLinearFilter; // 缩小取样用 mipmap，减少闪烁
    surface = makeSurface(); // 生成程序化表面纹理

    material = new THREE.ShaderMaterial({
      vertexShader, fragmentShader, depthTest: false, depthWrite: false, // 全屏单层，不需要深度缓冲
      uniforms: {
        uGarden: { value: texture }, // 背景图
        uSurface: { value: surface }, // 表面法线纹理
        uResolution: { value: new THREE.Vector2(innerWidth, innerHeight) }, // 视口尺寸
        uLight: { value: light.clone() }, // 光点位置（复制一份，避免后续 lerp 影响初始值）
        uTime: { value: 0 }, // 动画时间
        uRelief: { value: defaults.relief }, // 浮雕强度
        uDiffusion: { value: defaults.diffusion }, // 模糊/扩散强度
        uLightPower: { value: defaults.light }, // 光照强度
        uWire: { value: defaults.wire }, // 网格线强度
        uMotion: { value: defaults.motion }, // 位移呼吸强度
        uPreset: { value: 0 }, // 预设编号，0 为默认效果
        uImageAspect: { value: texture.image.width / texture.image.height } // 背景图宽高比，用于等比裁切
      }
    });
    mesh = new THREE.Mesh(new THREE.PlaneGeometry(2, 2), material); // 2×2 平面正好覆盖 [-1,1] 的裁剪空间
    scene.add(mesh);

    resize(); // 先按当前视口设一次尺寸
    renderer.render(scene, camera); // 立即渲染一帧，避免出现空白
    layer.classList.add('is-ready'); // 标记就绪，样式里据此淡入
    ready = true;

    window.addEventListener('pointermove', pointerMove, { passive: true }); // 被动监听，不阻塞滚动
    window.addEventListener('pointerdown', pointerMove, { passive: true }); // 触屏点击也能移动光点
    window.addEventListener('pointerout', pointerLeave);
    window.addEventListener('resize', resize);
    document.addEventListener('visibilitychange', visibility);
    canvas.addEventListener('webglcontextlost', (e) => {
      e.preventDefault(); // 阻止默认行为，浏览器才可能恢复上下文
      ready = false;
      cancelAnimationFrame(raf); // 停掉动画
      layer.classList.remove('is-ready'); // 退回静态背景
    });
    canvas.addEventListener('webglcontextrestored', () => {
      layer.classList.add('is-ready'); // 上下文恢复后重新淡入
      ready = true;
      last = performance.now(); // 重置时间基准
      raf = requestAnimationFrame(shade);
    });

    last = performance.now(); // 记录起始时间
    raf = requestAnimationFrame(shade); // 启动渲染循环
  }

  // 初始化失败（不支持 WebGL、图片 404 等）时清理资源并回退静态背景
  start().catch((error) => {
    console.warn('玻璃背景初始化失败，已回退静态背景：', error);
    disposed = true;
    cancelAnimationFrame(raf);
    layer.remove(); // 移除背景层，露出 styles.css 里的静态图
    texture?.dispose(); surface?.dispose(); material?.dispose(); // 释放纹理与材质占用的显存
    mesh?.geometry.dispose(); renderer?.dispose(); // 释放几何体与渲染器
  });

  // 页面被真正卸载时停止动画；进入往返缓存（persisted）时保留现场，返回时可继续
  window.addEventListener('pagehide', (e) => {
    if (!e.persisted) {
      disposed = true;
      cancelAnimationFrame(raf);
    }
  }, { once: true });
}

// 文档尚未解析完就等 DOMContentLoaded，否则立即执行
if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', init, { once: true });
} else {
  init();
}
