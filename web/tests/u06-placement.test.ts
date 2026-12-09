import { describe, expect, it } from "vitest";
import {
  NODE_BOX,
  freePositionNear,
  hitsAny,
  nextFreePosition,
  padBoxes,
  type PlacementBox,
} from "../flow-designer/node-metadata";

/** U06 判据（U06-01 拖拽避让 / U06-02 摆放不重叠）纯函数层锁定：
 *  节点盒 180×48、间距 40px 外扩；拖放落点撞既有节点时就近环扫避让。 */

const boxAt = (x: number, y: number, width = NODE_BOX.w, height = NODE_BOX.h) => ({ x, y, width, height });

describe("U06 画布摆放几何（u06-placement）", () => {
  it("padBoxes：BBox 外扩 40px 间距", () => {
    expect(padBoxes([boxAt(100, 200)])).toEqual([{ x: 60, y: 160, x2: 320, y2: 288 }]);
    expect(padBoxes([])).toEqual([]);
  });

  it("hitsAny：节点盒左上角点位与占位盒相交判定（含边界相切不算重叠）", () => {
    const boxes: PlacementBox[] = [{ x: 60, y: 160, x2: 320, y2: 288 }];
    expect(hitsAny(boxes, 100, 200)).toBe(true); // 落点在节点上
    expect(hitsAny(boxes, 0, 0)).toBe(false); // 远离
    expect(hitsAny(boxes, 320, 100)).toBe(false); // 恰好相切（x=b.x2 且 y 高于盒）
    expect(hitsAny(boxes, 319, 287)).toBe(true); // 盒内缘
  });

  it("nextFreePosition：空画布返回首个网格位；被占网格顺延到首个空闲位", () => {
    expect(nextFreePosition([])).toEqual({ x: 80, y: 100 });
    const occupied = padBoxes([boxAt(80, 100)]);
    const p = nextFreePosition(occupied);
    expect(hitsAny(occupied, p.x, p.y)).toBe(false); // 结果必不重叠
    expect(p).toEqual({ x: 300, y: 100 }); // 首位被占 → 下一格（stepX=220）
  });

  it("freePositionNear：落点空闲原样返回（落点即位置）", () => {
    const p = { x: 640, y: 340 };
    expect(freePositionNear([], p)).toEqual(p);
    expect(freePositionNear(padBoxes([boxAt(80, 100)]), p)).toEqual(p);
  });

  it("freePositionNear：落点被占时就近避让——环扫首个空闲位、结果必不重叠", () => {
    const occupied = padBoxes([boxAt(400, 300)]);
    const p = { x: 400, y: 300 }; // 正好落在既有节点上
    const q = freePositionNear(occupied, p);
    expect(hitsAny(occupied, q.x, q.y)).toBe(false);
    expect(q).toEqual({ x: 280, y: 180 }); // r=40/80 环全被占（间距 40），r=120 环首个空闲位
    const dist = Math.max(Math.abs(q.x - p.x), Math.abs(q.y - p.y));
    expect(dist).toBeLessThanOrEqual(160); // 远近于全局扫描的兜底位
    expect(q).not.toEqual(nextFreePosition(occupied));
  });

  it("freePositionNear：密铺场景兜底回全局扫描，结果仍不重叠", () => {
    // 主对角线密铺 25 节点，环扫 800px 内无空位时兜底
    const boxes: PlacementBox[] = [];
    for (let y = 100; y < 1400; y += 120) for (let x = 80; x < 1600; x += 220) boxes.push(...padBoxes([boxAt(x, y)]));
    const q = freePositionNear(boxes, { x: 80, y: 100 });
    expect(hitsAny(boxes, q.x, q.y)).toBe(false);
  });
});
