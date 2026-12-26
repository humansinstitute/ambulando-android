(install => {
  let port
  const queue = []
  const adapter = {
    postMessage(body) {
      if (port) return port.postMessage(body)
      if (queue.length >= 32) throw new Error("Quick Data unavailable")
      queue.push({body, deadline:performance.now()+10000})
    }
  }
  function connect(event) {
    if (event.data !== "amb.quickData" || event.ports.length !== 1) return
    window.removeEventListener("message", connect)
    port = event.ports[0]
    port.onmessage = adapter.onmessage
    for (const item of queue) {
      if (performance.now() < item.deadline) port.postMessage(item.body)
    }
    queue.length = 0
  }
  window.addEventListener("message", connect)
  install(adapter)
})
