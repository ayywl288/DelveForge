import { vi } from 'vitest'

export class StreamFixture extends EventTarget {
    closed = false
    onerror: (() => void) | null = null

    readonly url: string

    constructor(url: string) {
        super()
        this.url = url
    }

    frame(type: 'snapshot' | 'update', data: unknown) {
        this.dispatchEvent(new MessageEvent(type, { data: JSON.stringify(data) }))
    }

    close() { this.closed = true }
}

export function mockStreams(snapshot?: (url: string) => unknown) {
    const opened: StreamFixture[] = []
    vi.stubGlobal('EventSource', class extends StreamFixture {
        constructor(url: string) {
            super(url)
            opened.push(this)
            if (snapshot) Promise.resolve(snapshot(url)).then(view => this.frame('snapshot', view))
        }
    })
    return opened
}
