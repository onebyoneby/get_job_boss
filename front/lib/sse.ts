export type SSEListener = { name: string; handler: (event: MessageEvent) => void };

export type BackoffConfig = {
  initialDelayMs?: number;
  maxDelayMs?: number;
  factor?: number;
  jitter?: boolean;
};

export type SSEBackoffOptions = {
  listeners: SSEListener[];
  onOpen?: () => void;
  onError?: (error: any, attempt: number, delayMs: number) => void;
  backoff?: BackoffConfig;
};

export type SSEBackoffClient = {
  close: () => void;
};

/**
 * 同一 URL 的 EventSource 全标签页共享（引用计数）。
 *
 * 为什么需要共享：浏览器对同一来源（host:port）的 HTTP/1.1 并发连接数是硬上限（Chrome 为 6）。
 * 每开一个页面就会建立 1~2 条常驻 SSE（登录状态流 + 平台进度流），再叠加侧边栏与页面组件
 * 各自订阅同一条登录状态流，3 个标签页就能把 6 条连接占满 —— 之后所有普通请求（包括
 * /api/boss/list）在浏览器里排队等待，前端 20 秒超时后就报「请求超时（20 秒）」。
 *
 * 这里把「订阅」和「连接」拆开：一个 URL 只保留一条 EventSource，多个订阅者共用，
 * 最后一个订阅者退出时才真正关闭连接。
 */

type Subscriber = {
  handlers: { name: string; fn: (event: MessageEvent) => void }[];
  onOpen?: () => void;
  onError?: (error: any, attempt: number, delayMs: number) => void;
};

type Hub = {
  url: string;
  es: EventSource | null;
  attempt: number;
  reconnectTimer: number | null;
  subscribers: Set<Subscriber>;
  handleBeforeUnload: () => void;
};

const hubs = new Map<string, Hub>();

const DEFAULT_BACKOFF: Required<BackoffConfig> = {
  initialDelayMs: 1000,
  maxDelayMs: 30000,
  factor: 1.7,
  jitter: true,
};

const computeDelay = (cfg: Required<BackoffConfig>, n: number) => {
  const base = Math.min(cfg.initialDelayMs * Math.pow(cfg.factor, Math.max(0, n - 1)), cfg.maxDelayMs);
  if (!cfg.jitter) return base;
  const jitter = base * 0.3 * Math.random();
  return Math.floor(base - jitter);
};

const detach = (hub: Hub, sub: Subscriber) => {
  if (!hub.es) return;
  sub.handlers.forEach((h) => {
    try {
      hub.es?.removeEventListener(h.name, h.fn);
    } catch {}
  });
};

const attach = (hub: Hub, sub: Subscriber) => {
  if (!hub.es) return;
  sub.handlers.forEach((h) => {
    try {
      hub.es?.addEventListener(h.name, h.fn);
    } catch {}
  });
};

const destroyHub = (hub: Hub) => {
  if (hub.reconnectTimer != null) {
    clearTimeout(hub.reconnectTimer);
    hub.reconnectTimer = null;
  }
  try {
    hub.es?.close();
  } catch {}
  hub.es = null;
  if (typeof window !== 'undefined') {
    window.removeEventListener('beforeunload', hub.handleBeforeUnload);
  }
  hubs.delete(hub.url);
};

const connect = (hub: Hub, cfg: Required<BackoffConfig>) => {
  if (hub.subscribers.size === 0) return;
  try {
    const es = new EventSource(hub.url);
    hub.es = es;
    hub.subscribers.forEach((sub) => attach(hub, sub));

    es.onopen = () => {
      hub.attempt = 0;
      hub.subscribers.forEach((sub) => sub.onOpen?.());
    };

    es.onerror = (error) => {
      try {
        es.close();
      } catch {}
      if (hub.es === es) hub.es = null;
      if (hub.subscribers.size === 0) return;
      const nextAttempt = hub.attempt + 1;
      const delay = computeDelay(cfg, nextAttempt);
      hub.attempt = nextAttempt;
      hub.subscribers.forEach((sub) => sub.onError?.(error, nextAttempt, delay));
      if (hub.reconnectTimer != null) clearTimeout(hub.reconnectTimer);
      hub.reconnectTimer = window.setTimeout(() => connect(hub, cfg), delay);
    };
  } catch (err) {
    const nextAttempt = hub.attempt + 1;
    const delay = computeDelay(cfg, nextAttempt);
    hub.attempt = nextAttempt;
    hub.subscribers.forEach((sub) => sub.onError?.(err, nextAttempt, delay));
    if (hub.reconnectTimer != null) clearTimeout(hub.reconnectTimer);
    hub.reconnectTimer = window.setTimeout(() => connect(hub, cfg), delay);
  }
};

/**
 * 订阅一个 SSE 地址；同一 URL 的多个订阅者共享一条 EventSource。
 * 返回的 close() 只退订自己，最后一个订阅者退出时才关闭底层连接。
 */
export function createSSEWithBackoff(url: string, options: SSEBackoffOptions): SSEBackoffClient {
  if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
    return { close() {} };
  }

  const cfg: Required<BackoffConfig> = {
    initialDelayMs: options.backoff?.initialDelayMs ?? DEFAULT_BACKOFF.initialDelayMs,
    maxDelayMs: options.backoff?.maxDelayMs ?? DEFAULT_BACKOFF.maxDelayMs,
    factor: options.backoff?.factor ?? DEFAULT_BACKOFF.factor,
    jitter: options.backoff?.jitter ?? DEFAULT_BACKOFF.jitter,
  };

  const subscriber: Subscriber = {
    handlers: options.listeners.map((l) => ({ name: l.name, fn: (event: MessageEvent) => l.handler(event) })),
    onOpen: options.onOpen,
    onError: options.onError,
  };

  let hub = hubs.get(url);
  const isNewHub = !hub;

  if (!hub) {
    const created: Hub = {
      url,
      es: null,
      attempt: 0,
      reconnectTimer: null,
      subscribers: new Set<Subscriber>(),
      handleBeforeUnload: () => {
        created.subscribers.clear();
        destroyHub(created);
      },
    };
    hubs.set(url, created);
    hub = created;
  }

  hub.subscribers.add(subscriber);

  if (isNewHub || !hub.es) {
    connect(hub, cfg);
  } else {
    attach(hub, subscriber);
  }

  if (isNewHub) {
    window.addEventListener('beforeunload', hub.handleBeforeUnload);
  }

  let closed = false;
  return {
    close() {
      if (closed) return;
      closed = true;
      const current = hubs.get(url);
      if (!current) return;
      current.subscribers.delete(subscriber);
      detach(current, subscriber);
      if (current.subscribers.size === 0) {
        destroyHub(current);
      }
    },
  };
}
