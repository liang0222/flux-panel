const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const { test } = require("node:test");
const vm = require("node:vm");
const React = require("react");
const { act, create } = require("react-test-renderer");
const ts = require("typescript");

const sourcePath = path.join(__dirname, "../src/pages/forward.tsx");
const { outputText } = ts.transpileModule(fs.readFileSync(sourcePath, "utf8"), {
  compilerOptions: {
    target: ts.ScriptTarget.ES2020,
    module: ts.ModuleKind.CommonJS,
    jsx: ts.JsxEmit.ReactJSX,
    esModuleInterop: true,
  },
});

function createHarness(t, createForwardsBatch, options = {}) {
  const wrapper = (name) =>
    function MockComponent({ children, ...props }) {
      const renderedChildren =
        typeof children === "function" ? children(() => {}) : children;
      return React.createElement("mock-" + name, props, renderedChildren);
    };

  const mocks = {
    "@heroui/card": {
      Card: wrapper("card"),
      CardBody: wrapper("card-body"),
      CardHeader: wrapper("card-header"),
    },
    "@heroui/button": {
      Button: ({ children, onPress, isDisabled, isLoading }) =>
        React.createElement(
          "button",
          { onClick: onPress, disabled: isDisabled || isLoading },
          children,
        ),
    },
    "@heroui/input": {
      Input: wrapper("input"),
      Textarea: ({ children, label, onChange, value, isDisabled, placeholder }) =>
        React.createElement("textarea", {
          "aria-label": label,
          onChange,
          value,
          disabled: isDisabled,
          placeholder,
        }, children),
    },
    "@heroui/select": {
      Select: ({ children, label, selectedKeys, onSelectionChange, isDisabled }) => {
        const selectedValue = Array.from(selectedKeys || [])[0] || "";
        return React.createElement(
          "select",
          {
            "aria-label": label,
            value: selectedValue,
            disabled: isDisabled,
            onChange: (event) => onSelectionChange(new Set([event.target.value])),
          },
          children,
        );
      },
      SelectItem: ({ children }) => React.createElement("option", null, children),
    },
    "@heroui/modal": {
      Modal: ({ isOpen, children }) => (isOpen ? children : null),
      ModalContent: wrapper("modal-content"),
      ModalHeader: wrapper("modal-header"),
      ModalBody: wrapper("modal-body"),
      ModalFooter: wrapper("modal-footer"),
    },
    "@heroui/chip": { Chip: wrapper("chip") },
    "@heroui/spinner": { Spinner: wrapper("spinner") },
    "@heroui/switch": { Switch: wrapper("switch") },
    "@heroui/alert": { Alert: wrapper("alert") },
    "@heroui/accordion": {
      Accordion: wrapper("accordion"),
      AccordionItem: wrapper("accordion-item"),
    },
    "react-hot-toast": {
      __esModule: true,
      default: { success() {}, error() {} },
    },
    "@dnd-kit/core": {
      DndContext: wrapper("dnd-context"),
      closestCenter: () => {},
      KeyboardSensor: function KeyboardSensor() {},
      PointerSensor: function PointerSensor() {},
      useSensor: () => ({}),
      useSensors: () => [],
    },
    "@dnd-kit/sortable": {
      arrayMove: (items, from, to) => {
        const result = [...items];
        result.splice(to, 0, result.splice(from, 1)[0]);
        return result;
      },
      SortableContext: wrapper("sortable-context"),
      sortableKeyboardCoordinates: () => {},
      rectSortingStrategy: () => {},
      useSortable: () => ({
        attributes: {},
        listeners: {},
        setNodeRef() {},
        transform: null,
        transition: undefined,
      }),
    },
    "@dnd-kit/utilities": { CSS: { Transform: { toString: () => "" } } },
    "@/api/network": { getPanelRevision: () => 0 },
    "@/api": {
      createForward: async () => ({ code: 0 }),
      createForwardsBatch,
      getForwardList: async () => ({ code: 0, data: options.forwards || [] }),
      deleteForwardsBatch: options.deleteForwardsBatch,
      updateForward: async () => ({ code: 0 }),
      deleteForward: async () => ({ code: 0 }),
      forceDeleteForward: async () => ({ code: 0 }),
      userTunnel: async () => ({ code: 0, data: [{ id: 7, name: "测试隧道" }] }),
      pauseForwardService: async () => ({ code: 0 }),
      resumeForwardService: async () => ({ code: 0 }),
      diagnoseForward: async () => ({ code: 0, data: { results: [] } }),
      updateForwardOrder: async () => ({ code: 0 }),
    },
    "@/utils/jwt": { JwtUtil: { getUserIdFromToken: () => options.userId ?? null } },
  };

  const exports = {};
  const context = {
    exports,
    module: { exports },
    require: (name) =>
      Object.hasOwn(mocks, name) ? mocks[name] : require(name),
    console,
    localStorage: {
      getItem: (key) => key === "forward-view-mode" ? options.viewMode : null,
      setItem() {},
    },
    window: {
      innerWidth: 1280,
      addEventListener() {},
      removeEventListener() {},
      confirm: () => false,
    },
  };
  vm.runInNewContext(outputText, context, { filename: sourcePath });

  let renderer;
  act(() => {
    renderer = create(React.createElement(exports.default));
  });
  t.after(() => act(() => renderer.unmount()));

  return { renderer };
}

function buttonByText(renderer, text) {
  return renderer.root
    .findAllByType("button")
    .find((button) => button.children.includes(text));
}

function forward(id, userId = 1, tunnelId = 7) {
  return {
    id, userId, tunnelId, name: "转发-" + id, userName: "用户-" + userId,
    tunnelName: "隧道-" + tunnelId, inIp: "127.0.0.1:" + id, remoteAddr: "localhost:80",
    strategy: "fifo", status: 1, serviceRunning: true,
  };
}

function checkAll(renderer, text, index = 0) {
  const labels = renderer.root.findAllByType("label").filter(label => label.children.includes(text));
  act(() => labels[index].findByType("input").props.onChange({ target: { checked: true } }));
}

test("group selection stays with the owner and tunnel, deselection and cancellation do not delete", async (t) => {
  const calls = [];
  const options = {
    viewMode: "grouped",
    forwards: [forward(1), forward(2), forward(3, 2), forward(4, 1, 8)],
    deleteForwardsBatch: async (ids) => {
      calls.push([...ids]);
      options.forwards = options.forwards.filter(item => !ids.includes(item.id));
      return { code: 0, data: ids.map(id => ({ id, success: true })) };
    },
  };
  const { renderer } = createHarness(t, undefined, options);
  await act(async () => {});
  const press = text => act(async () => buttonByText(renderer, text).props.onClick());
  await press("批量删除");
  assert.equal(buttonByText(renderer, "删除所选").props.disabled, true);
  checkAll(renderer, "全选该用户");
  const selectedCards = renderer.root.findAllByType("input")
    .filter(input => input.props.checked && input.props["aria-label"]);
  assert.deepEqual(selectedCards.map(input => input.props["aria-label"].split("，")[0]),
    ["选择 转发-1", "选择 转发-2", "选择 转发-4"]);
  await press("取消");
  await press("批量删除");
  checkAll(renderer, "全选本隧道");
  const first = renderer.root.findByProps({ "aria-label": "选择 转发-1，入口 127.0.0.1:1" });
  act(() => first.props.onChange({ target: { checked: false } }));
  await press("删除所选");
  assert.deepEqual(calls, []);
  await press("确认删除");
  assert.deepEqual(calls, [[2]]);
  assert.ok(buttonByText(renderer, "批量删除"));
  assert.deepEqual(options.forwards.map(item => item.id), [1, 3, 4]);
});

test("direct selection batches only visible forwards and retains unconfirmed IDs for retry", async (t) => {
  const calls = [];
  const options = {
    userId: 1,
    forwards: [...Array.from({ length: 101 }, (_, index) => forward(index + 1)), forward(102, 2)],
    deleteForwardsBatch: async (ids) => {
      calls.push([...ids]);
      if (calls.length === 2) throw new Error("offline");
      const data = ids.map(id => ({ id, success: id !== 4 || calls.length > 2, message: "节点未确认" }));
      options.forwards = options.forwards.filter(item => !data.some(r => r.id === item.id && r.success));
      return { code: 0, data: data.reverse() };
    },
  };
  const { renderer } = createHarness(t, undefined, options);
  await act(async () => {});
  const press = text => act(async () => buttonByText(renderer, text).props.onClick());
  await press("批量删除");
  checkAll(renderer, "全选");
  await press("删除所选");
  await press("确认删除");
  assert.deepEqual(calls.map(ids => ids.length), [100, 1]);
  assert.match(JSON.stringify(renderer.toJSON()), /节点未确认/);
  await press("返回列表");
  await press("删除所选");
  await press("确认删除");
  assert.deepEqual(calls[2], [4, 101]);
  assert.deepEqual(options.forwards.map(item => item.id), [102]);
});

test("changing accounts stops pending batches and clears the previous selection", async (t) => {
  const calls = [];
  const options = {
    userId: 1,
    forwards: [forward(1), forward(2, 1, 8), forward(3, 2)],
    deleteForwardsBatch: async (ids) => {
      calls.push([...ids]);
      options.userId = 2;
      return { code: 0, data: ids.map(id => ({ id, success: true })) };
    },
  };
  const { renderer } = createHarness(t, undefined, options);
  await act(async () => {});
  const press = text => act(async () => buttonByText(renderer, text).props.onClick());
  await press("批量删除");
  checkAll(renderer, "全选");
  await press("删除所选");
  await press("确认删除");
  assert.deepEqual(calls, [[1]]);
  assert.ok(buttonByText(renderer, "批量删除"));
  assert.match(JSON.stringify(renderer.toJSON()), /转发-3/);
});

test("imports in batches of 100 and keeps partial failures visible in the import modal", async (t) => {
  const batchCalls = [];
  let resolveSecondBatch;
  const harness = createHarness(t, (items) => {
    batchCalls.push(items);
    if (batchCalls.length === 2) {
      return new Promise((resolve) => {
        resolveSecondBatch = resolve;
      });
    }
    return Promise.resolve({
      code: 0,
      data: items.map((item, index) => ({
        index,
        success: index !== 4,
        message: index === 4 ? "模拟创建失败" : "创建成功",
        forwardName: item.name,
      })),
    });
  });

  await act(async () => {
    await Promise.resolve();
    await Promise.resolve();
  });

  await act(async () => buttonByText(harness.renderer, "导入").props.onClick());
  const tunnelSelect = harness.renderer.root.findByProps({ "aria-label": "选择导入隧道" });
  await act(async () => tunnelSelect.props.onChange({ target: { value: "7" } }));

  const importTextarea = harness.renderer.root.findByProps({ "aria-label": "导入数据" });
  const inputLines = Array.from({ length: 101 }, (_, index) =>
    "example-" + index + ".com:443|转发-" + index + "|",
  ).join("\n");
  await act(async () =>
    importTextarea.props.onChange({ target: { value: inputLines } }),
  );

  let importPromise;
  await act(async () => {
    importPromise = buttonByText(harness.renderer, "开始导入").props.onClick();
    await Promise.resolve();
    await Promise.resolve();
    await Promise.resolve();
  });

  assert.deepEqual(batchCalls.map((items) => items.length), [100, 1]);
  assert.match(JSON.stringify(harness.renderer.toJSON()), /正在导入转发数据/);
  const progress = harness.renderer.root.findByProps({ role: "progressbar" });
  assert.equal(progress.props["aria-valuemax"], 101);
  assert.equal(progress.props["aria-valuenow"], 100);
  assert.equal(tunnelSelect.props.disabled, true);

  await act(async () => {
    resolveSecondBatch({
      code: 0,
      data: [{ index: 0, success: true, message: "创建成功", forwardName: "转发-20" }],
    });
    await importPromise;
  });

  const rendered = JSON.stringify(harness.renderer.toJSON());
  assert.match(rendered, /模拟创建失败/);
  assert.match(rendered, /转发-4/);
  const summary = harness.renderer.root
    .findAllByType("span")
    .find((element) => element.children.join("") === "成功：100 / 总计：101");
  assert.ok(summary);
});
