import {expect, test} from 'bun:test'
import {readFileSync} from 'node:fs'

const source = readFileSync(new URL('../../app/src/main/assets/quick-data.js', import.meta.url), 'utf8')
function setup(handle) {
  const window = {}
  const port = {postMessage(body) {
    const req = JSON.parse(body)
    port.onmessage({data: JSON.stringify({seq:req.seq, ...handle(req)})})
  }}
  new Function('window','port',source + '(port)')(window,port)
  return window.ambulando.data
}
test('create, update and surface stale versions', async () => {
  let result = null
  const data = setup(req => {
    if (req.op === 'set') {
      if (req.version !== (result?.version ?? 0)) return {error:'conflict'}
      result = {data:req.data, version:req.version+1}
    }
    return {result}
  })
  expect(await data.set('title','a')).toBe('a')
  expect(await data.set('title','b')).toBe('b')
  result.version++
  await expect(data.set('title','c')).rejects.toThrow('conflict')
  expect(await data.get('title')).toBe('b')
})
test('collection operations carry observed revisions', async () => {
  const calls = []
  const row = {id:'x', version:2, data:{answer:'A'}}
  const responses = setup(req => {
    calls.push(req)
    return {result:req.op === 'list' ? [row] : row}
  }).collection('responses')
  await responses.add(row.data)
  await responses.list()
  await responses.update('x',{answer:'B'})
  await responses.delete('x')
  expect(calls.map(r=>r.version)).toEqual([undefined,undefined,2,2])
  expect(calls.every(r=>r.collection==='responses')).toBe(true)
})
test('document queues until its one port connects', async () => {
  const bootstrap = readFileSync(new URL('../../app/src/main/assets/quick-data-bootstrap.js', import.meta.url), 'utf8')
  const listeners = new Map()
  const window = {
    addEventListener: (name, fn) => listeners.set(name,fn),
    removeEventListener: name => listeners.delete(name)
  }
  new Function('window', bootstrap + '(' + source + ')')(window)
  const read = window.ambulando.data.get('title')
  const port = {postMessage(body) {
    const {seq} = JSON.parse(body)
    port.onmessage({data: JSON.stringify({seq, result:{version:1,data:'Saved'}})})
  }}
  listeners.get('message')({data:'amb.quickData', ports:[port]})
  expect(await read).toBe('Saved')
  expect(listeners.size).toBe(0)
})
