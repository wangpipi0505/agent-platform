/**
 * U13 线 B：风格图自动提色（前端 canvas，明确不用 AI）。
 * 流程：上传 PNG/JPG ≤5MiB → 缩放 ≤256px 边长采样 → k-means 聚类
 * （k=6，迭代 ≤10）→ 按占比×饱和度加权选主色 → 派生 surface（降饱和降明度
 * 至中性域）与 textOn（对比度选黑白）→ 产出 AssistantTheme 草稿填入线 A
 * 表单。护栏：聚类结果均为极暗/极亮（纯白底/纯黑底）时主色回退取中位明度
 * 簇（不产出黑/白极端主色）。算法只产草稿，人工确认定稿。
 *
 * 纯函数与 canvas 读取分离：extractThemeFromImageData 可在 vitest（node）
 * 直接单测；extractThemeFromImageFile 仅浏览器调用。
 */
import {
  bestReadableTextOn,
  contrastRatio,
  mixHex,
  parseHexColor,
  rgbToHex,
  type AssistantTheme,
} from "./assistant-theme";

export const MAX_IMAGE_BYTES = 5 * 1024 * 1024;
export const MAX_SAMPLE_EDGE = 256;
export const KMEANS_K = 6;
export const KMEANS_MAX_ITER = 10;

export type Rgb = { r: number; g: number; b: number };

export type ColorCluster = {
  center: Rgb;
  hex: string;
  /** 簇内像素占比 0..1。 */
  share: number;
  /** HSL 饱和度 0..1（简单 max-min/255 近似即可满足加权需求）。 */
  saturation: number;
  /** 相对亮度 0..1（WCAG）。 */
  lightness: number;
};

export type ThemeExtraction = {
  draft: AssistantTheme;
  /** 聚类色板（按 share 降序），预览面板展示。 */
  swatches: { hex: string; share: number }[];
  /** 选中的主色。 */
  brand: string;
  /** 是否触发了纯白/纯黑底回退。 */
  fallback: "none" | "median-lightness";
};

/** 确定性伪随机（mulberry32）：k-means 初始化可复现，测试与提色结果稳定。 */
function seededRandom(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

export function saturationOf({ r, g, b }: Rgb): number {
  const max = Math.max(r, g, b);
  const min = Math.min(r, g, b);
  return max === 0 ? 0 : (max - min) / max;
}

function squaredDistance(a: Rgb, b: Rgb): number {
  const dr = a.r - b.r;
  const dg = a.g - b.g;
  const db = a.b - b.b;
  return dr * dr + dg * dg + db * db;
}

/** 采样非透明像素；maxPixels 上限内等距抽取（≤256px 图 ≤65536 像素，全量）。 */
export function samplePixels(
  data: Uint8ClampedArray,
  maxPixels = 65536,
): Rgb[] {
  const all: Rgb[] = [];
  for (let i = 0; i < data.length; i += 4) {
    if (data[i + 3] < 128) continue; // 透明像素不参与聚类
    all.push({ r: data[i], g: data[i + 1], b: data[i + 2] });
  }
  if (all.length <= maxPixels) return all;
  const step = all.length / maxPixels;
  const picked: Rgb[] = [];
  for (let i = 0; i < maxPixels; i++) picked.push(all[Math.floor(i * step)]);
  return picked;
}

/** k-means（k=6，迭代 ≤10，确定性初始化）。 */
export function kmeans(
  pixels: Rgb[],
  k = KMEANS_K,
  maxIter = KMEANS_MAX_ITER,
  seed = 20261209,
): ColorCluster[] {
  if (!pixels.length) return [];
  const random = seededRandom(seed);
  // k-means++ 风格初始化：首心随机，后续按距离平方加权。
  const centers: Rgb[] = [pixels[Math.floor(random() * pixels.length)]];
  while (centers.length < k) {
    const distances = pixels.map((p) =>
      Math.min(...centers.map((c) => squaredDistance(p, c))),
    );
    const total = distances.reduce((sum, d) => sum + d, 0);
    if (total === 0) break;
    let target = random() * total;
    let index = 0;
    for (; index < pixels.length; index++) {
      target -= distances[index];
      if (target <= 0) break;
    }
    centers.push(pixels[Math.min(index, pixels.length - 1)]);
  }
  const assign = new Array<number>(pixels.length).fill(0);
  for (let iter = 0; iter < maxIter; iter++) {
    let moved = false;
    for (let i = 0; i < pixels.length; i++) {
      let best = 0;
      let bestDistance = Infinity;
      for (let c = 0; c < centers.length; c++) {
        const d = squaredDistance(pixels[i], centers[c]);
        if (d < bestDistance) {
          bestDistance = d;
          best = c;
        }
      }
      if (assign[i] !== best) {
        assign[i] = best;
        moved = true;
      }
    }
    const sums = centers.map(() => ({ r: 0, g: 0, b: 0, n: 0 }));
    for (let i = 0; i < pixels.length; i++) {
      const bucket = sums[assign[i]];
      bucket.r += pixels[i].r;
      bucket.g += pixels[i].g;
      bucket.b += pixels[i].b;
      bucket.n += 1;
    }
    for (let c = 0; c < centers.length; c++) {
      if (!sums[c].n) continue;
      centers[c] = {
        r: sums[c].r / sums[c].n,
        g: sums[c].g / sums[c].n,
        b: sums[c].b / sums[c].n,
      };
    }
    if (!moved && iter > 0) break;
  }
  const counts = centers.map(() => 0);
  for (const a of assign) counts[a] += 1;
  return centers
    .map((center, index) => ({
      center,
      hex: rgbToHex(center),
      share: counts[index] / pixels.length,
      saturation: saturationOf(center),
      lightness: relativeLightness(center),
    }))
    .filter((cluster) => cluster.share > 0)
    .sort((a, b) => b.share - a.share);
}

function relativeLightness({ r, g, b }: Rgb): number {
  return (
    (0.2126 * channelLinear(r) + 0.7152 * channelLinear(g) + 0.0722 * channelLinear(b))
  );
}
function channelLinear(raw: number): number {
  const v = raw / 255;
  return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
}

const EXTREME_LIGHT = 0.92;
const EXTREME_DARK = 0.08;

/**
 * 加权选主色：weight = share × (0.3 + 0.7×饱和度)——占比保证"主"，饱和度
 * 保证落在品牌色而非灰底。护栏：全部簇都极亮（≥0.92）或极暗（≤0.08）
 * （纯白底图/纯黑底图）→ 回退取中位明度簇，不产出黑/白极端主色。
 */
export function pickBrandColor(clusters: ColorCluster[]): {
  brand: string;
  fallback: "none" | "median-lightness";
} {
  if (!clusters.length) return { brand: "#0ea5e9", fallback: "none" };
  const allExtreme = clusters.every(
    (c) => c.lightness >= EXTREME_LIGHT || c.lightness <= EXTREME_DARK,
  );
  if (allExtreme) {
    const sorted = [...clusters].sort((a, b) => a.lightness - b.lightness);
    // 中位明度簇（偶数取偏上一档）；并列时取占比更高者。
    const median = sorted[Math.min(sorted.length - 1, Math.floor(sorted.length / 2))];
    return { brand: median.hex, fallback: "median-lightness" };
  }
  const eligible = clusters.filter(
    (c) => c.lightness > EXTREME_DARK && c.lightness < EXTREME_LIGHT,
  );
  let best = eligible[0] ?? clusters[0];
  let bestWeight = -1;
  for (const cluster of eligible.length ? eligible : clusters) {
    const weight = cluster.share * (0.3 + 0.7 * cluster.saturation);
    if (weight > bestWeight) {
      bestWeight = weight;
      best = cluster;
    }
  }
  return { brand: best.hex, fallback: "none" };
}

/**
 * 从主色派生 AssistantTheme 草稿（暗色域）：surface=主色降饱和+压明度至
 * 中性深色域；textOn=对比度选黑白（构造性达标 ≥4.5）。radius/密度/位置/
 * 文案不猜——留给集成方（算法只产草稿，人工确认定稿）。
 */
export function deriveThemeDraft(brand: string, mode: "dark" | "light" = "dark"): AssistantTheme {
  const rgb = parseHexColor(brand) ?? parseHexColor("#0ea5e9")!;
  if (mode === "light") {
    const surface = rgbToHex({
      r: rgb.r + (255 - rgb.r) * 0.88,
      g: rgb.g + (255 - rgb.g) * 0.88,
      b: rgb.b + (255 - rgb.b) * 0.88,
    });
    const tinted = mixHex(surface, brand, 0.06);
    return { brandColor: brand, surface: tinted, mode: "light" };
  }
  // 暗色域：向中性深色收敛（保留少量主色色相作可辨识的底色）。
  const anchor = parseHexColor("#0f1623")!;
  const surface = rgbToHex({
    r: (rgb.r * 0.28 + anchor.r * 0.72) * 0.6,
    g: (rgb.g * 0.28 + anchor.g * 0.72) * 0.6,
    b: (rgb.b * 0.28 + anchor.b * 0.72) * 0.6,
  });
  return {
    brandColor: brand,
    surface,
    textOn: bestReadableTextOn(brand),
    mode: "dark",
  };
}

/** 纯函数入口：RGBA 像素 → 主题草稿（vitest 可直接构造像素单测）。 */
export function extractThemeFromImageData(
  data: Uint8ClampedArray,
  mode: "dark" | "light" = "dark",
): ThemeExtraction {
  const pixels = samplePixels(data);
  const clusters = kmeans(pixels);
  const picked = pickBrandColor(clusters);
  const draft = deriveThemeDraft(picked.brand, mode);
  return {
    draft,
    swatches: clusters.map((c) => ({ hex: c.hex, share: c.share })),
    brand: picked.brand,
    fallback: picked.fallback,
  };
}

/** 浏览器入口：File → canvas 采样 → 草稿（仅前端调用；node 无 canvas）。 */
export async function extractThemeFromImageFile(
  file: File,
  mode: "dark" | "light" = "dark",
): Promise<ThemeExtraction> {
  if (!/^image\/(png|jpeg)$/.test(file.type))
    throw Error("仅支持 PNG/JPG 格式的风格图");
  if (file.size > MAX_IMAGE_BYTES)
    throw Error("风格图不能超过 5MiB，请压缩后重试");
  const bitmap = await createImageBitmap(file);
  try {
    const scale = Math.min(
      1,
      MAX_SAMPLE_EDGE / Math.max(bitmap.width, bitmap.height),
    );
    const width = Math.max(1, Math.round(bitmap.width * scale));
    const height = Math.max(1, Math.round(bitmap.height * scale));
    const canvas = document.createElement("canvas");
    canvas.width = width;
    canvas.height = height;
    const context = canvas.getContext("2d", { willReadFrequently: true });
    if (!context) throw Error("当前浏览器不支持画布采样，请改用线 A 手工配置");
    context.drawImage(bitmap, 0, 0, width, height);
    const { data } = context.getImageData(0, 0, width, height);
    return extractThemeFromImageData(data, mode);
  } finally {
    bitmap.close();
  }
}

/** 主色相角差（0..180）：判据 U13-03 "主色落在截图主色相 ±20°" 的口径。 */
export function hueDistance(a: string, b: string): number {
  const hue = (hex: string): number => {
    const rgb = parseHexColor(hex);
    if (!rgb) return 0;
    const { r, g, b: bb } = rgb;
    const max = Math.max(r, g, bb) / 255;
    const min = Math.min(r, g, bb) / 255;
    if (max === min) return -1; // 无色相
    const d = max - min;
    const rn = r / 255;
    const gn = g / 255;
    const bn = bb / 255;
    let h = 0;
    if (max === rn) h = ((gn - bn) / d) % 6;
    else if (max === gn) h = (bn - rn) / d + 2;
    else h = (rn - gn) / d + 4;
    h *= 60;
    return h < 0 ? h + 360 : h;
  };
  const ha = hue(a);
  const hb = hue(b);
  if (ha < 0 || hb < 0) return 0;
  const diff = Math.abs(ha - hb) % 360;
  return diff > 180 ? 360 - diff : diff;
}

/** 预览面板展示：textOn 相对主色的对比度（供界面即时校验提示）。 */
export function textOnRatio(brand: string, textOn: string): number {
  return contrastRatio(textOn, brand);
}
