// Capabilities are explicit server metadata; absent fields on old catalogs are false.
export function supportsVision(catalog, modelId) {
  if (modelId === 'system') return catalog?.systemVisionSupported === true
  return catalog?.profiles?.some(profile => profile.id === modelId && profile.visionSupported === true) === true
}

export function imageAttachmentHint(attachments, visionSupported) {
  if (!attachments.some(file => file.mime?.startsWith('image/'))) return ''
  return visionSupported ? '已附图片 · 支持视觉理解' : '当前模型不支持视觉 · 图片将尝试 OCR 降级或仅预览'
}

export function clipboardImages(event) {
  // Let the textarea's native paste insert any accompanying text at the cursor.
  // Image files use the same upload path, size and attachment limits as file input.
  return Array.from(event.clipboardData?.items || [])
    .filter(item => item.kind === 'file' && item.type.startsWith('image/'))
    .map(item => item.getAsFile())
    .filter(Boolean)
}
