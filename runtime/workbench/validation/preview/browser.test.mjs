import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { mkdtemp, rmdir, unlink, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { test } from 'node:test'

import { waitForBrowserEndpoint } from './browser.mjs'

test('a successful Windows launcher exit can precede the browser endpoint', async t => {
    const profile = await mkdtemp(join(tmpdir(), 'df-preview-launcher-test-'))
    const endpoint = join(profile, 'DevToolsActivePort')
    t.after(async () => {
        await unlink(endpoint)
        await rmdir(profile)
    })
    const launcher = Object.assign(new EventEmitter(), { exitCode: 0, signalCode: null })
    const ready = waitForBrowserEndpoint(profile, launcher)
    await writeFile(endpoint, '12345\r\n/devtools/browser/fixture')
    assert.deepEqual(await ready, ['12345', '/devtools/browser/fixture'])
})

test('a failed browser launch reports its exit code immediately', async () => {
    const launcher = Object.assign(new EventEmitter(), { exitCode: 7, signalCode: null })
    await assert.rejects(waitForBrowserEndpoint('', launcher), /Browser exited with code 7/)
})
