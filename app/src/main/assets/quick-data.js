// Inject at document start with a per-document WebMessagePort.
(port => {
  const pending = new Map()
  const versions = new Map()
  let sequence = 0
  port.onmessage = ({data}) => {
    const reply = JSON.parse(data)
    const job = pending.get(reply.seq)
    if (!job) return
    pending.delete(reply.seq)
    clearTimeout(job.timer)
    if (reply.error) job.reject(new Error(reply.error))
    else job.resolve(reply.result)
  }
  function call(request) {
    return new Promise((resolve, reject) => {
      if (pending.size >= 32) throw new Error('Quick Data busy')
      const seq = ++sequence
      const body = JSON.stringify({...request, seq})
      const timer = setTimeout(() => {
        pending.delete(seq)
        reject(new Error('Save status unknown. Refresh Quick Data.'))
      }, 15000)
      pending.set(seq, {resolve, reject, timer})
      try { port.postMessage(body) }
      catch (error) {
        clearTimeout(timer)
        pending.delete(seq)
        reject(error)
      }
    })
  }
  function remember(key, row) {
    const version = row?.version ?? 0
    if (version >= (versions.get(key) ?? 0)) versions.set(key, version)
    return row
  }
  async function get(key) {
    return remember('key/' + key, await call({op:'get', key}))?.data
  }
  function collection(collection) {
    const cache = id => JSON.stringify([collection, id])
    function track(row) { return remember(cache(row.id), row) }
    return {
      list: async () => (await call({op:'list', collection})).map(track),
      add: async data => track(await call({op:'add', collection, data})),
      update: async (id, data) => track(await call({
        op:'update', collection, id, data, version:versions.get(cache(id))
      })),
      delete: async id => {
        await call({op:'delete', collection, id, version:versions.get(cache(id))})
        versions.delete(cache(id))
      }
    }
  }
  window.ambulando ??= {}
  window.ambulando.data = {
    get, collection,
    list: async () => (await call({op:'list'})).map(row => remember('key/' + row.key, row)),
    async set(key, data) {
      const slot = 'key/' + key
      if (!versions.has(slot)) await get(key)
      return remember(slot, await call({op:'set', key, data, version:versions.get(slot)})).data
    }
  }
})
