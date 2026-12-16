<script setup>
import { computed, ref } from 'vue'
import { api, errorMessage } from '../workspace-api'

const props = defineProps({
  sampleText: { type: String, default: '' },
})
const emit = defineEmits(['transcript'])

const listening = ref(false)
const speaking = ref(false)
const statusText = ref('浏览器本地 Web Speech 就绪（网关默认关闭）')
const error = ref('')

const hasRecognition = computed(() => typeof window !== 'undefined' && !!(window.SpeechRecognition || window.webkitSpeechRecognition))
const hasSynthesis = computed(() => typeof window !== 'undefined' && 'speechSynthesis' in window)

function toggleListen() {
  error.value = ''
  const Ctor = typeof window !== 'undefined' ? (window.SpeechRecognition || window.webkitSpeechRecognition) : null
  if (!Ctor) {
    statusText.value = '当前浏览器无 Web Speech 语音识别接口，请使用文本输入或字幕上传 (.srt/.vtt/.lrc)'
    return
  }
  const rec = new Ctor()
  rec.lang = 'zh-CN'
  rec.interimResults = false
  listening.value = true
  statusText.value = '正在聆听语音输入…'
  rec.onresult = ev => {
    const text = ev?.results?.[0]?.[0]?.transcript || ''
    if (text) emit('transcript', text)
    listening.value = false
    statusText.value = '已采集语音转写'
  }
  rec.onerror = () => { listening.value = false; statusText.value = '语音识别已停止' }
  rec.onend = () => { listening.value = false }
  rec.start()
}

async function speakOrCheckGateway() {
  error.value = ''
  const text = (props.sampleText || '').trim()
  if (!text) { error.value = '暂无可朗读内容'; return }
  if (hasSynthesis.value) {
    try {
      const utter = new SpeechSynthesisUtterance(text.slice(0, 300))
      utter.lang = 'zh-CN'
      utter.onend = () => { speaking.value = false }
      speaking.value = true
      window.speechSynthesis.speak(utter)
      statusText.value = '正在使用浏览器本地 TTS 朗读'
      return
    } catch { speaking.value = false }
  }
  try {
    await api.post('/ai/voice/speak', { text: text.slice(0, 300), mode: 'redact' })
    statusText.value = '已通过语音安全脱敏网关'
  } catch (e) {
    error.value = errorMessage(e)
  }
}
</script>

<template>
  <div class="voice-bar" data-testid="voice-control-bar">
    <button type="button" class="vb-btn" :disabled="listening" @click="toggleListen" data-testid="voice-stt-btn">
      {{ listening ? '聆听中…' : hasRecognition ? '语音输入' : '语音输入 (无麦克风支持)' }}
    </button>
    <button type="button" class="vb-btn" :disabled="!sampleText" @click="speakOrCheckGateway" data-testid="voice-tts-btn">
      {{ speaking ? '朗读中…' : '朗读摘要 / 检查网关' }}
    </button>
    <span class="vb-status" data-testid="voice-status">{{ statusText }}</span>
    <span v-if="error" class="vb-err" role="alert">{{ error }}</span>
  </div>
</template>

<style scoped>
.voice-bar{display:flex;align-items:center;gap:8px;flex-wrap:wrap;padding:8px 12px;border:1px solid #dbe4ef;border-radius:10px;background:#f8fafc;margin-bottom:12px;font-size:12px}
.vb-btn{border:1px solid #cbd5e1;background:#fff;color:#0f172a;border-radius:7px;padding:5px 10px;font-size:12px;cursor:pointer}
.vb-btn:disabled{opacity:.5;cursor:not-allowed}
.vb-status{color:#475569}
.vb-err{color:#b91c1c}
</style>
