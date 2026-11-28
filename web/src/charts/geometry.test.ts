import { axisFormat, isolated, runs, thin } from "./geometry";

test("runs are the consecutive stretches where a predicate holds", () => {
  expect(runs([0, 1, 1, 0, 1], (v) => v === 1)).toEqual([
    [1, 2],
    [4, 4],
  ]);
  expect(runs([], () => true)).toEqual([]);
});

test("ticks are thinned to fit their labels", () => {
  expect(thin([0, 24, 48, 72, 96, 120], 300, 76)).toEqual([0, 48, 96]);
  expect(thin([0, 24], 800, 76)).toEqual([0, 24]);
});

test("axis labels are in full under 10,000 and compact from there", () => {
  expect(axisFormat(4000)(2500)).toBe("2,500");
  expect(axisFormat(6)(2.5)).toBe("2.5");
  expect(axisFormat(40_000)(20_000)).toBe("20K");
  expect(axisFormat(40_000)(0)).toBe("0");
});

test("a point without defined neighbours is drawn as a marker", () => {
  const v = [1, null, 2, 3, null, 4];
  expect(isolated(v, (x) => x != null)).toEqual([0, 5]);
});
