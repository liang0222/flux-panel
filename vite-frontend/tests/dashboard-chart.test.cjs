const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");
const vm = require("node:vm");
const React = require("react");
const { act, create } = require("react-test-renderer");
const ts = require("typescript");

const sourcePath = path.join(__dirname, "../src/pages/dashboard.tsx");
const { outputText } = ts.transpileModule(fs.readFileSync(sourcePath, "utf8"), {
  compilerOptions: {
    module: ts.ModuleKind.CommonJS,
    jsx: ts.JsxEmit.ReactJSX,
    esModuleInterop: true,
  },
});

function createHarness(t, observerAvailable = true) {
  let resolvePackage;
  const packageResponse = new Promise((resolve) => {
    resolvePackage = resolve;
  });
  const observers = [];
  const storage = new Map([["admin", "true"]]);
  const wrapper = ({ children }) => React.createElement("div", null, children);
  const mocks = {
    "@heroui/card": { Card: wrapper, CardBody: wrapper, CardHeader: wrapper },
    "@heroui/button": { Button: wrapper },
    "@heroui/modal": {
      Modal: ({ isOpen, children }) => (isOpen ? children : null),
      ModalContent: wrapper,
      ModalHeader: wrapper,
      ModalBody: wrapper,
    },
    "react-hot-toast": Object.assign(() => {}, { error() {} }),
    "@/api": {
      getUserPackageInfo: () => packageResponse,
      getCurrentFlowRate: async () => ({ code: 0, data: null }),
    },
    "@/components/flow-trend-chart": {
      __esModule: true,
      default: () => React.createElement("flow-chart"),
    },
  };
  const exports = {};
  const context = {
    exports,
    module: { exports },
    require: (name) =>
      Object.hasOwn(mocks, name) ? mocks[name] : require(name),
    console,
    localStorage: {
      getItem: (key) => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, value),
    },
    document: { visibilityState: "visible" },
    window: { setInterval: () => 1, clearInterval() {} },
  };
  if (observerAvailable) {
    context.IntersectionObserver = class {
      constructor(callback) {
        this.callback = callback;
        this.targets = [];
        this.disconnected = false;
        observers.push(this);
      }
      observe(target) {
        this.targets.push(target);
      }
      disconnect() {
        this.disconnected = true;
      }
    };
  }
  vm.runInNewContext(outputText, context, { filename: sourcePath });
  let renderer;
  act(() => {
    renderer = create(React.createElement(exports.default), {
      createNodeMock: (element) => ({ type: element.type }),
    });
  });
  t.after(() => act(() => renderer.unmount()));
  return {
    renderer,
    observers,
    chartCount: () => renderer.root.findAllByType("flow-chart").length,
    async finishLoading(statisticsFlows = [{ id: 1, time: "00:00", flow: 1 }]) {
      await act(async () => {
        resolvePackage({
          code: 0,
          data: {
            userInfo: { flow: 100, inFlow: 0, outFlow: 0, num: 10 },
            statisticsFlows,
            tunnelPermissions: [],
            forwards: [],
          },
        });
      });
    },
  };
}

test("observes the chart after asynchronous data mounts its container", async (t) => {
  const harness = createHarness(t);
  assert.equal(harness.observers.length, 0);
  assert.equal(harness.chartCount(), 0);
  await harness.finishLoading();
  assert.equal(harness.observers.length, 1);
  const observer = harness.observers[0];
  assert.equal(observer.targets.length, 1);
  act(() => observer.callback([{ isIntersecting: false }]));
  assert.equal(harness.chartCount(), 0);
  await act(async () => observer.callback([{ isIntersecting: true }]));
  assert.equal(harness.chartCount(), 1);
  assert.equal(observer.disconnected, true);
  assert.equal(harness.observers.length, 1);
});

test("loads the chart after data arrives without IntersectionObserver", async (t) => {
  const harness = createHarness(t, false);
  assert.equal(harness.chartCount(), 0);
  await harness.finishLoading();
  assert.equal(harness.chartCount(), 1);
});

test("empty statistics keep the empty state without observing a missing container", async (t) => {
  const harness = createHarness(t);
  await harness.finishLoading([]);
  assert.equal(harness.observers.length, 0);
  assert.equal(harness.chartCount(), 0);
  assert.match(JSON.stringify(harness.renderer.toJSON()), /暂无流量统计数据/);
});

test("disconnects an offscreen observer when the dashboard unmounts", async (t) => {
  const harness = createHarness(t);
  await harness.finishLoading();
  assert.equal(harness.observers.length, 1);
  const observer = harness.observers[0];
  assert.equal(observer.disconnected, false);
  act(() => harness.renderer.unmount());
  assert.equal(observer.disconnected, true);
});
