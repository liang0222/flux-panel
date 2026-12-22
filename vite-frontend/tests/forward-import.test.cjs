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
    module: ts.ModuleKind.CommonJS,
    jsx: ts.JsxEmit.ReactJSX,
    esModuleInterop: true,
  },
});

function createHarness(t, createForwardsBatch) {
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
    "@/api": {
      createForward: async () => ({ code: 0 }),
      createForwardsBatch,
      getForwardList: async () => ({ code: 0, data: [] }),
      updateForward: async () => ({ code: 0 }),
      deleteForward: async () => ({ code: 0 }),
      forceDeleteForward: async () => ({ code: 0 }),
      userTunnel: async () => ({ code: 0, data: [{ id: 7, name: "测试隧道" }] }),
      pauseForwardService: async () => ({ code: 0 }),
      resumeForwardService: async () => ({ code: 0 }),
      diagnoseForward: async () => ({ code: 0, data: { results: [] } }),
      updateForwardOrder: async () => ({ code: 0 }),
    },
    "@/utils/jwt": { JwtUtil: { getUserIdFromToken: () => null } },
  };

  const exports = {};
  const context = {
    exports,
    module: { exports },
    require: (name) =>
      Object.hasOwn(mocks, name) ? mocks[name] : require(name),
    console,
    localStorage: { getItem: () => null, setItem() {} },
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
