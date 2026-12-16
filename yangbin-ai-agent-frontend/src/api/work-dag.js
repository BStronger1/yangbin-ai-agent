import { api } from '../workspace-api'

const base = '/ai/work/dag/runs'
const runPath = runId => `${base}/${encodeURIComponent(runId)}`
const deliveryPath = id => `/ai/work/runs/${encodeURIComponent(id)}`
export const workDagApi = {
  list: config => api.get(base, config),
  get: (runId, config) => api.get(runPath(runId), config),
  create: (input, config) => api.post(base, input, config),
  retry: (runId, nodeId, config) => api.post(`${runPath(runId)}/nodes/${encodeURIComponent(nodeId)}/retry`, {}, config),
  cancel: (runId, config) => api.post(`${runPath(runId)}/cancel`, {}, config),
  eventsUrl: runId => api.getUri({ url: `${runPath(runId)}/events` }),
  resume: (id, input, config) => api.post(`${deliveryPath(id)}/resume`, input, config),
  exportDocument: (id, format, config) => api.get(`${deliveryPath(id)}/export`, { ...config, params: { format }, responseType: 'blob' }),
  exportMarkdown: (runId, config) => api.get(`${runPath(runId)}/export`, { ...config, params: { format: 'markdown' }, responseType: 'blob' }),
}
