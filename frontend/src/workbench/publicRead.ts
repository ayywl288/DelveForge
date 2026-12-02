/** 已打开面板的公开 GET 共用一个在途读取。期间的失效只留下最新一次重读。 */
export function publicRead<T>(read: () => Promise<T>, apply: (value: T) => void) {
    let revision = 0, closed = false
    let active: Promise<void> | undefined

    async function drain() {
        try {
            let observed: number
            do {
                observed = revision
                try {
                    const value = await read()
                    if (!closed && observed === revision) apply(value)
                } catch (error) {
                    if (!closed && observed === revision) throw error
                }
            } while (!closed && observed !== revision)
        } finally {
            active = undefined
        }
    }

    function refresh() {
        if (closed) return Promise.resolve()
        revision++
        return active ??= drain()
    }
    return { refresh, close() { closed = true } }
}
