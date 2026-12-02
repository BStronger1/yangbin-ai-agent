<script setup>
import { computed } from 'vue'
import { imageAttachmentHint } from '../vision'
const props = defineProps({ attachments: { type: Array, default: () => [] }, supported: Boolean })
const hint = computed(() => imageAttachmentHint(props.attachments, props.supported))
</script>
<template><p v-if="hint" class="vision-attachment-hint" data-testid="vision-attachment-hint" role="status">{{hint}}</p></template>
<style scoped>
.vision-attachment-hint{margin:4px 0 8px;color:var(--yb-ink-muted,#7d8797);font-size:11px;line-height:1.5;overflow-wrap:anywhere}
</style>
