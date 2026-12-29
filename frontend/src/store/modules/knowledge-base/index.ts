import { REQUEST_ID_KEY } from '~/packages/axios/src';
import { nanoid } from '~/packages/utils/src';

const maxConcurrentChunksPerFile = 4;

export const useKnowledgeBaseStore = defineStore(SetupStoreId.KnowledgeBase, () => {
  const auth = useAuthStore();
  const tasks = ref<Api.KnowledgeBase.UploadTask[]>([]);
  const activeUploads = new Set<Api.KnowledgeBase.UploadTask>();

  function isCurrentTask(task: Api.KnowledgeBase.UploadTask) {
    return task.userId === String(auth.userInfo.id) && tasks.value.includes(task);
  }

  // 正常退出和鉴权失效都停止排队及在途分片，迟到的回调通过任务对象身份被丢弃。
  function resetUploads() {
    tasks.value.forEach(task => task.requestIds?.forEach(id => request.cancelRequest(id)));
    tasks.value = [];
    activeUploads.clear();
  }

  function mergeUploadedChunks(currentUploadedChunks: number[], latestUploadedChunks: number[]) {
    return Array.from(new Set([...currentUploadedChunks, ...latestUploadedChunks])).sort((a, b) => a - b);
  }

  async function uploadChunk(task: Api.KnowledgeBase.UploadTask, chunkIndex: number): Promise<boolean> {
    if (!isCurrentTask(task)) return false;
    const totalChunks = Math.ceil(task.totalSize / chunkSize);

    const chunkStart = chunkIndex * chunkSize;
    const chunkEnd = Math.min(chunkStart + chunkSize, task.totalSize);
    const chunk = task.file.slice(chunkStart, chunkEnd);

    const requestId = nanoid();
    task.requestIds ??= [];
    task.requestIds.push(requestId);
    const { error, data } = await request<Api.KnowledgeBase.Progress>({
      url: '/upload/chunk',
      method: 'POST',
      data: {
        file: chunk,
        fileMd5: task.fileMd5,
        chunkIndex,
        totalSize: task.totalSize,
        fileName: task.fileName,
        orgTag: task.orgTag,
        isPublic: task.isPublic ?? false
      },
      headers: {
        'Content-Type': 'multipart/form-data',
        [REQUEST_ID_KEY]: requestId
      },
      timeout: 10 * 60 * 1000
    });

    task.requestIds = task.requestIds.filter(id => id !== requestId);

    if (error || !isCurrentTask(task)) return false;
    task.uploadedChunks = mergeUploadedChunks(task.uploadedChunks, data.uploaded);
    task.progress = Number.parseFloat(((task.uploadedChunks.length / totalChunks) * 100).toFixed(2));

    return true;
  }

  async function uploadChunksInParallel(task: Api.KnowledgeBase.UploadTask, chunkIndexes: number[]) {
    if (chunkIndexes.length === 0) return;

    let uploadError: Error | null = null;
    const workerCount = Math.min(maxConcurrentChunksPerFile, chunkIndexes.length);
    const runWorker = async (): Promise<void> => {
      if (uploadError) return;

      const chunkIndex = chunkIndexes.shift();
      if (chunkIndex === undefined) return;

      const success = await uploadChunk(task, chunkIndex);
      if (!success) {
        uploadError = new Error(`分片 ${chunkIndex} 上传失败`);
        return;
      }

      await runWorker();
    };
    const workers = Array.from({ length: workerCount }, () => runWorker());

    await Promise.all(workers);

    if (uploadError) throw uploadError;
  }

  async function mergeFile(task: Api.KnowledgeBase.UploadTask) {
    if (!isCurrentTask(task)) return false;
    const requestId = nanoid();
    task.requestIds ??= [];
    task.requestIds.push(requestId);
    try {
      const { error, data } = await request<Api.KnowledgeBase.MergeResult>({
        url: '/upload/merge',
        method: 'POST',
        headers: { [REQUEST_ID_KEY]: requestId },
        data: { fileMd5: task.fileMd5, fileName: task.fileName }
      });
      if (error || !isCurrentTask(task)) return false;

      task.status = UploadStatus.Completed;
      task.progress = 100;
      task.estimatedEmbeddingTokens = data?.estimatedEmbeddingTokens;
      task.estimatedChunkCount = data?.estimatedChunkCount;
      task.vectorizationStatus = 'PROCESSING';
      task.vectorizationErrorMessage = null;
      task.actualEmbeddingTokens = undefined;
      task.actualChunkCount = undefined;

      if (data?.estimatedEmbeddingTokens) {
        const tokenLabel = Number(data.estimatedEmbeddingTokens).toLocaleString();
        const chunkLabel = Number(data.estimatedChunkCount || 0).toLocaleString();
        window.$message?.success(`上传完成，预计向量化消耗 ${tokenLabel} Tokens（${chunkLabel} 个切片）`);
      }
      return true;
    } catch {
      return false;
    } finally {
      task.requestIds = task.requestIds.filter(id => id !== requestId);
    }
  }

  // 续传状态属于当前登录用户，不能拿其他上传人的同内容记录发片。
  async function resumeUpload(task: Api.KnowledgeBase.UploadTask, file: File) {
    if (!isCurrentTask(task) || task.status !== UploadStatus.Break) return false;
    const { error, data } = await request<Api.KnowledgeBase.Progress>({
      url: '/upload/status',
      params: { file_md5: task.fileMd5 }
    });
    if (error || !isCurrentTask(task) || task.status !== UploadStatus.Break) return false;
    task.file = file;
    task.progress = data.progress;
    task.uploadedChunks = data.uploaded;
    task.status = UploadStatus.Pending;
    startUpload();
    return true;
  }

  async function enqueueUpload(form: Api.KnowledgeBase.Form) {
    const file = form.fileList[0]?.file;
    if (!auth.userInfo.id || !file) return;
    const userId = String(auth.userInfo.id);
    const queue = tasks.value;
    const md5 = await calculateMD5(file);
    if (queue !== tasks.value || userId !== String(auth.userInfo.id)) return;

    const existingTask = tasks.value.find(t => t.userId === userId && t.fileMd5 === md5);
    if (existingTask) {
      if (existingTask.status === UploadStatus.Completed) {
        window.$message?.error('文件已存在');
        return;
      } else if (existingTask.status === UploadStatus.Pending || existingTask.status === UploadStatus.Uploading) {
        window.$message?.error('文件正在上传中');
        return;
      } else if (existingTask.status === UploadStatus.Break) {
        await resumeUpload(existingTask, file);
        return;
      }
    }

    const newTask: Api.KnowledgeBase.UploadTask = {
      userId,
      file,
      fileMd5: md5,
      fileName: file.name,
      totalSize: file.size,
      public: form.isPublic,
      isPublic: form.isPublic,
      uploadedChunks: [],
      progress: 0,
      status: UploadStatus.Pending,
      orgTag: form.orgTag,
      vectorizationStatus: null,
      vectorizationErrorMessage: null
    };

    newTask.orgTagName = form.orgTagName ?? null;

    tasks.value.push(newTask);
    startUpload();
  }

  /** 启动文件上传的异步函数 该函数负责从待上传队列中启动文件上传任务，并管理并发上传的数量 */
  async function startUpload() {
    // 限制可同时上传的文件个数
    if (activeUploads.size >= 3) return;
    const task = tasks.value.find(
      t => t.file && t.userId === String(auth.userInfo.id) && t.status === UploadStatus.Pending && !activeUploads.has(t)
    );
    if (!task) return;
    task.status = UploadStatus.Uploading;
    activeUploads.add(task);

    const totalChunks = Math.ceil(task.totalSize / chunkSize);

    try {
      const pendingChunkIndexes: number[] = [];
      for (let i = 0; i < totalChunks; i += 1) {
        if (!task.uploadedChunks.includes(i)) {
          pendingChunkIndexes.push(i);
        }
      }

      await uploadChunksInParallel(task, pendingChunkIndexes);

      if (!isCurrentTask(task)) return;
      if (task.uploadedChunks.length !== totalChunks) {
        throw new Error('分片上传未完成');
      }

      const success = await mergeFile(task);
      if (!success) throw new Error('文件合并失败');
    } catch {
      if (isCurrentTask(task)) task.status = UploadStatus.Break;
    } finally {
      // 无论成功或失败，都从活跃队列中移除
      activeUploads.delete(task);
      startUpload();
    }
  }

  return {
    tasks,
    resetUploads,
    resumeUpload,
    enqueueUpload,
    startUpload
  };
});
