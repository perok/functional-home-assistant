// Runs JavaScript for the suites (`fh.view.testkit.JsHost`): a request is a line
// of JSON on stdin and its answer a line on stdout, one at a time. It ends with
// its stdin, so with the JVM that started it.
const vm = require("node:vm")

const MAX_STEPS = 100_000

const scripts = []
const contexts = new Map()
let opened = 0

/** What a call left as microtasks has run once this resolves. */
const drained = () => new Promise(setImmediate)

/** What an answer can carry: a function or an object stays here. */
const plain = (v) => (v === undefined || typeof v === "object" || typeof v === "function" ? null : v)

const handlers = {
  compile: ({ name, source }) => scripts.push(new vm.Script(source, { filename: name })) - 1,
  open: ({ globals }) => {
    // An ordinary global object: every access to a contextified one goes through
    // an interceptor, which the page's code would pay for each name it reads.
    contexts.set(++opened, Object.assign(vm.createContext(vm.constants.DONT_CONTEXTIFY), globals))
    return opened
  },
  run: ({ context, script }) => scripts[script].runInContext(contexts.get(context)),
  eval: ({ context, source }) => vm.runInContext(source, contexts.get(context)),
  call: ({ context, object, method, args }) => contexts.get(context)[object][method](...args),
  /** Calls `method` until it is false, each call's microtasks run in between. */
  exhaust: async ({ context, object, method }) => {
    const target = contexts.get(context)[object]
    for (let i = 0; target[method](); i++) {
      if (i > MAX_STEPS) throw new Error(`${method} never says it is done`)
      await drained()
    }
  },
  close: ({ context }) => void contexts.delete(context),
}

const answer = async (line) => {
  const { op, ...request } = JSON.parse(line)
  let reply
  try {
    reply = { value: plain(await handlers[op](request)) }
  } catch (e) {
    reply = { error: String((e && e.stack) || e) }
  }
  await drained()
  process.stdout.write(JSON.stringify(reply) + "\n")
}

// A browser goes on after a promise nobody caught, where Node ends.
process.on("unhandledRejection", () => {})

// Not `readline`, which also ends a line at U+2028, legal in a JSON string.
let buffer = ""
process.stdin.setEncoding("utf8").on("data", (chunk) => {
  buffer += chunk
  if (!chunk.endsWith("\n")) return
  const line = buffer
  buffer = ""
  answer(line)
})
