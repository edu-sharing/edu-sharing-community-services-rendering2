import express from 'express'
import * as H5P from '@lumieducation/h5p-server';
import {IRequestWithUser } from "@lumieducation/h5p-express";
import multer from "multer";
import {promises as fsPromises} from "fs";
import os from "os";
import {Collection} from "mongodb"
import EduSharingModel, {LibraryScope} from "./EduSharingModel";
import {H5pError, Logger} from "@lumieducation/h5p-server";
import {parseDataSize} from "./dataSize";
import {createScopedPlayer, importPackage, mainLibraryUbername, PackageLibraryStore} from "./packageLibraries";
import {H5PDeps} from "./createH5PEditor";
import {createImportEditor} from "./importEditor";
import {withImportTemporaryStorage} from "./importTemporaryStorage";
import {normalizeKeyPrefix} from "./s3Scopes";
import {createImportQueue, getImportQueueStatus} from "./importQueue";
import {importErrorBody, importErrorStatus} from "./importErrors";
import {getS3PoolStatus, resetS3Pool} from "./s3Pool";
import {metadataWithNodeTitle, NODE_TITLE_HEADER, nodeTitleFromHeader} from "./nodeTitle";

/**
 * Everything the per-package library cache needs, or `undefined` when the feature is off.
 */
export interface PackageLibraries {
    store: PackageLibraryStore
    deps: H5PDeps
}

const log = new Logger("Router")

/**
 * Whether this mapping points at a package whose libraries are gone.
 *
 * Only ever true for a mapping written in per-package mode (`libraryScope: 'package'`): those
 * libraries live solely in the package's own cache directory, so losing it - a wiped volume, a
 * pod rescheduled without one - leaves content that cannot be rendered. Nothing else notices,
 * because the lookup treats "a mapping exists" as "already imported" and the player silently
 * ignores libraries it cannot find, which together produce a blank page and HTTP 200.
 *
 * A mapping without `libraryScope` is served from the shared global storage and is unaffected.
 */
const isPackageLibrariesMissing = async (
    mapping: {contentId: string; libraryScope?: LibraryScope},
    packageLibraries?: PackageLibraries
): Promise<boolean> => {
    if (mapping.libraryScope !== 'package') {
        return false
    }
    // Switched back to global mode: the libraries are equally unreachable, the global store never
    // received them.
    if (!packageLibraries) {
        return true
    }
    return !(await packageLibraries.store.storageFor(mapping.contentId))
}

/**
 * Drops a mapping whose libraries are gone, together with the content it points at, so the next
 * lookup misses and the package is imported again.
 *
 * Deleting the content as well is what keeps the re-import clean: it would otherwise be orphaned in
 * Mongo and S3, since a re-import creates a new content id. A failure to delete it must not stop the
 * mapping from going - without that, the lookup would keep reporting the broken package as imported.
 */
const discardStaleMapping = async (
    mapping: {nodeId: string; contentId: string},
    h5pEditor: H5P.H5PEditor,
    eduCollection: Collection,
    user: H5P.IUser,
    packageLibraries?: PackageLibraries
): Promise<void> => {
    log.warn(
        `Libraries of content ${mapping.contentId} (node ${mapping.nodeId}) are missing from the ` +
        `package library cache - discarding it so the package is imported again.`
    )
    try {
        await h5pEditor.deleteContent(mapping.contentId, user)
    } catch (error: any) {
        log.warn(`Could not delete stale content ${mapping.contentId}: ${error.message}`)
    }
    try {
        await packageLibraries?.store.remove(mapping.contentId)
    } catch (error: any) {
        log.warn(`Could not remove stale library cache of ${mapping.contentId}: ${error.message}`)
    }
    await eduCollection.deleteOne({nodeId: mapping.nodeId})
}

/**
 * Creates and configures an Express router for managing H5P content with EduSharing integration.
 *
 * This router provides endpoints for EduSharing functionality including retrieving and managing
 * H5P content (by nodeId or contentId), uploading packages, rendering H5P content, deleting content,
 * and checking service health.
 *
 * @param {H5P.H5PEditor} h5pEditor - H5P editor instance for managing content creation and updates.
 * @param {H5P.H5PPlayer} h5pPlayer - H5P player instance for rendering content.
 * @param {string | "auto"} [languageOverride="auto"] - Language override setting for the H5P player,
 *                                                      defaults to 'auto', which will use the language
 *                                                      in the request or fall back to English.
 * @param {Collection} eduCollection - MongoDB collection instance for managing EduSharing mapping of
 *                                      content and node IDs.
 *
 * @returns {express.Router} An Express router configured with endpoints for interacting with EduSharing
 *                           data and H5P functionality.
 *
 * Available Endpoints:
 * - GET `/edusharing/nodeid/:nodeId`: Fetches the contentId associated with a given nodeId.
 * - GET `/edusharing/contentid/:contentId`: Retrieves the nodeId associated with a given contentId.
 * - POST `/edusharing`: Uploads an H5P package for a given nodeId and links it to the contentId.
 * - GET `/:contentId`: Renders an H5P player page for the given contentId.
 * - DELETE `/edusharing/:nodeHash`: Deletes H5P content and its EduSharing mapping using a node's hash.
 * - GET `/edusharing/buckets`: Retrieves AWS S3 bucket configuration details.
 * - GET `/edusharing/ping`: Health check endpoint for ensuring the service is running.
 */
const router = (
    h5pEditor: H5P.H5PEditor,
    h5pPlayer: H5P.H5PPlayer,
    languageOverride: string | 'auto' = 'auto',
    eduCollection: Collection,
    packageLibraries?: PackageLibraries,
    /** Needed for imports with disk temp storage in global mode; `index.ts` always passes it. */
    deps?: H5PDeps
): express.Router => {
    const router = express.Router()
    // Spooled to disk, not held in memory: uploads wait their turn in the import queue, and with a
    // package of several hundred MB per waiting request a backlog used to fill the container's RAM.
    // The import works on the file itself - handing it over as a Buffer would cap packages at 2 GiB
    // (fs.readFile's limit), keep a second copy in memory and make the library write a third to disk.
    // The file is removed once the request is done.
    const upload = multer({storage: multer.diskStorage({destination: process.env.H5P_UPLOAD_DIR || os.tmpdir()})})
    // Imports run one at a time (see importQueue.ts). Only with per-package library caches may the
    // queue move on from an import that blew its deadline - they do not share state with each other.
    const importQueue = createImportQueue(
        packageLibraries !== undefined,
        // What a stuck import waits on is almost always an S3 socket that will never answer.
        () => resetS3Pool('import exceeded its deadline')
    )

    router.get('/edusharing/nodeid/:nodeId', async (request: IRequestWithUser, response) => {
        const result = await eduCollection.findOne({nodeId: request.params.nodeId})
        if (!result || !result.contentId) {
            log.info(`Content ID for node ${request.params.nodeId} not found. It needs to be added.`)
            response.status(404).end();
            return
        }
        // This lookup is what decides whether the rendering service imports the package at all, so it
        // is the right place to notice that a previous import is no longer serviceable: reporting a
        // miss here re-imports it, instead of handing out a content id that renders empty.
        if (await isPackageLibrariesMissing(result as any, packageLibraries)) {
            await discardStaleMapping(
                {nodeId: result.nodeId, contentId: result.contentId},
                h5pEditor, eduCollection, request.user, packageLibraries
            )
            response.status(404).end()
            return
        }
        log.info(`Content ID for node ${request.params.nodeId} found: ${result.contentId}.`)
        response.send(JSON.stringify({ contentId: result.contentId }))
        response.status(200).end()
    })

    router.get('/edusharing/contentid/:contentId', async (request, response) => {
        const result = await eduCollection.findOne({contentId: request.params.contentId})
        if (!result || !result.nodeId) {
            log.info(`Node ID for content ${request.params.contentId} not found. It needs to be added.`)
            response.status(404).end();
        } else {
            log.info(`Node ID for content ${request.params.contentId} found: ${result.nodeId}.`)
            response.send(JSON.stringify({ nodeId: result.nodeId }))
            response.status(200).end()
        }
    })

    router.post(
        '/edusharing', upload.single('file'), async (request: IRequestWithUser, response) => {
            const uploadedFile = request.file?.path
            try {
                if (!request.body.nodeId || !uploadedFile) {
                    log.error(`Missing param: nodeId or file. File upload aborted.`)
                    response.status(400).send('Malformed request').end();
                    return;
                }
                const nodeId = request.body.nodeId
                log.info(`Starting H5P package upload for nodeId ${request.body.nodeId}.`)

                let contentId: string
                // Size of this package's isolated library set; reported so the rendering service can
                // track it and let its CacheCleaner free the library volume. 0 in global mode, where
                // the package has no library set of its own.
                let libraryBytes = 0
                if (packageLibraries) {
                    // The whole import runs as one queued task: installing libraries and storing the
                    // content must both see the same staging area from start to finish.
                    const imported = await importQueue.run(async () => importPackage(
                        packageLibraries.deps,
                        packageLibraries.store,
                        uploadedFile,
                        request.user
                    ))
                    contentId = imported.contentId
                    libraryBytes = imported.libraryBytes
                } else {
                    // Storing the content belongs to the queued task as well: it copies every content
                    // file from the temporary to the content storage, which is as much S3 traffic as
                    // the library installation and must neither overlap another import nor run unbounded.
                    contentId = await importQueue.run(async () => {
                        const importInto = async (editor: H5P.H5PEditor) => {
                            const result = await editor.uploadPackage(
                                uploadedFile,
                                request.user,
                                {onlyInstallLibraries: false}
                            )

                            log.info(`Valid H5P data imported for nodeId: ${request.body.nodeId}.`)

                            return editor.saveOrUpdateContent(
                                undefined,
                                result.parameters,
                                result.metadata,
                                mainLibraryUbername(result.metadata),
                                request.user
                            )
                        }
                        // Disk temp storage: the import gets its own editor over the same shared library storage
                        // and lock, with a temp directory that lives exactly as long as this task.
                        if (deps?.temporaryStorageMode === 'disk') {
                            return withImportTemporaryStorage(deps, temporaryStorage => importInto(
                                createImportEditor(deps, h5pEditor.libraryStorage, temporaryStorage,
                                    deps.editorOptions.lockProvider)))
                        }
                        return importInto(h5pEditor)
                    })
                }
                log.info(`Lumi content Id for ES-Node ${request.body.nodeId} successfully created: ${contentId}.`)
                // Recording the scope is what lets the lookup above tell a package whose libraries
                // live only in the per-package cache from one served by the global storage.
                const eduEntry = new EduSharingModel(nodeId, contentId, packageLibraries ? 'package' : undefined)
                await eduCollection.insertOne(eduEntry)
                response.send(JSON.stringify({ contentId, libraryBytes }));
                log.info(`Lumi upload process for ES-Node ${request.body.nodeId} was successful.`)
                response.status(200).end();
            } catch (error) {
                log.error(`Lumi upload not successful. Error message: ${error.message}`)
                // The status tells the caller whether another attempt can help (see importErrorStatus), the body
                // why the package was rejected (see importErrorBody).
                const status = importErrorStatus(error)
                response.status(status).json(importErrorBody(error));
            } finally {
                // The spooled upload is only needed for the import. If the request was aborted before
                // multer finished, there may be no usable path.
                if (uploadedFile) {
                    await fsPromises.rm(uploadedFile, {force: true}).catch((error: any) =>
                        log.warn(`Could not remove spooled upload ${uploadedFile}: ${error.message}`))
                }
            }
        }
    )

    router.get(
        `/:contentId`,
        async (req: IRequestWithUser, res) => {
            const contentId = req.params.contentId as string
            log.info(`Starting rendering of H5P Player for content ID ${contentId}`)
            try {
                // Content imported with per-package isolation renders against its own libraries.
                // Anything without a package cache - everything imported before the feature was
                // switched on - falls back to the shared player over the global storage.
                const scopedStorage = packageLibraries
                    ? await packageLibraries.store.storageFor(contentId)
                    : undefined
                if (!scopedStorage) {
                    // Falling back is only correct for content the global storage actually holds. For
                    // a package-scoped import whose cache is gone it would render an empty page with
                    // HTTP 200, because the player silently ignores libraries it cannot find - so say
                    // so instead. The lookup route repairs this by re-importing the package.
                    const mapping = await eduCollection.findOne({contentId: contentId})
                    if (mapping && await isPackageLibrariesMissing(mapping as any, packageLibraries)) {
                        log.error(
                            `Libraries of content ${contentId} are missing from the package ` +
                            `library cache - refusing to render an empty page.`
                        )
                        res.status(404).end()
                        return
                    }
                }
                const player = scopedStorage
                    ? createScopedPlayer(packageLibraries.deps, contentId, scopedStorage)
                    : h5pPlayer

                // Both players read the content from the content storage the editor uses as well.
                const metadataOverride = await metadataWithNodeTitle(
                    h5pEditor.contentManager,
                    contentId,
                    req.user,
                    nodeTitleFromHeader(req.headers[NODE_TITLE_HEADER])
                )

                const h5pPage = await player.render(
                    contentId,
                    req.user,
                    languageOverride === 'auto'
                        ? req.language ?? 'en'
                        : languageOverride,
                    {
                        metadataOverride,
                        showCopyButton: false,
                        showDownloadButton: false,
                        showFrame: true,
                        showH5PIcon: true,
                        showLicenseButton: true,
                        contextId:
                            typeof req.query.contextId === 'string'
                                ? req.query.contextId
                                : undefined,
                        asUserId:
                            typeof req.query.asUserId === 'string'
                                ? req.query.asUserId
                                : undefined,
                        readOnlyState:
                            typeof req.query.readOnlyState === 'string'
                                ? req.query.readOnlyState === 'yes'
                                : undefined
                    }
                );
                res.send(h5pPage);
                log.info(`Rendering successful. Content Id: ${contentId}`)
                res.status(200).end();
            } catch (error) {
                log.error(`Rendering not successful. Content Id: ${contentId}. Error message: ${error.message}`)
                res.status(500).end(error.message);
            }
        }
    );

    router.delete("/edusharing/:nodeHash", async (request: IRequestWithUser, response) => {
        const result = await eduCollection.findOne({nodeId: request.params.nodeHash})
        if (!result || !result.contentId) {
            log.warn(`Requested node for deletion not found: ${request.params.nodeHash}`)
            response.status(404).end()
            return
        }
        try {
            await h5pEditor.deleteContent(result.contentId, request.user)
            // Done here rather than through the editor's `contentWasDeleted` hook: H5PEditor calls
            // that hook without awaiting it, so a failure would surface as an unhandled rejection
            // and the libraries would leak silently.
            if (packageLibraries) {
                await packageLibraries.store.remove(result.contentId)
            }
            await eduCollection.deleteOne({nodeId: request.params.nodeHash})
            response.status(204).end()
        } catch (error: any) {
            if (error instanceof H5pError) {
                log.warn(`Deletion failed with H5PError: ${error.message}`)
                response.status(error.httpStatusCode).end()
            } else {
                response.status(500).end()
            }
        }
    })

    router.get("/edusharing/buckets", async (_req, res) => {
        // Quota for the content bucket, enforced by rendering2's CacheCleaner. A plain byte count or
        // a human-readable size (e.g. "10GB", see parseDataSize); unset/empty => no limit. Kept
        // alongside the bucket name so both live in the same place instead of being duplicated into
        // rendering2's own repository registration. A misconfigured value must not break this
        // endpoint — it's polled by every admin dashboard tick and by the daily CacheCleaner.
        let contentBucketQuota: number | undefined
        if (process.env.CONTENT_AWS_S3_BUCKET_QUOTA) {
            try {
                contentBucketQuota = parseDataSize(process.env.CONTENT_AWS_S3_BUCKET_QUOTA)
            } catch (error) {
                log.warn(`Ignoring invalid CONTENT_AWS_S3_BUCKET_QUOTA: ${(error as Error).message}`)
            }
        }
        const buckets: Record<string, unknown> = {
            contentBucket: process.env.CONTENT_AWS_S3_BUCKET,
            contentBucketQuota,
            // The key prefix of lumi's content storage, "" when none. The rendering service needs it to
            // tell lumi's objects from others in a shared bucket.
            contentKeyPrefix: normalizeKeyPrefix(process.env.CONTENT_AWS_S3_KEY_PREFIX)
        }
        // Only reported when the per-package cache is active and its size is known. Like the buckets above
        // it is a soft limit: lumi reports it and never rejects an import for it. The rendering service's
        // CacheCleaner frees the cache when it is over the limit, by deleting least-recently-used content
        // (libraries and mapping included, so the package is imported again when needed). Left out - and
        // the CacheCleaner skips it - on a first start, while the size is still being measured: 0 would
        // only make the cache look empty.
        if (packageLibraries) {
            const {usedBytes, quotaBytes, known} = packageLibraries.store.usage()
            if (known) {
                buckets.libraryCache = {
                    usedBytes,
                    quota: quotaBytes || undefined,
                    evictable: false
                }
            }
        }
        res.send(JSON.stringify(buckets))
        res.status(200).end()
    })

    router.get("/edusharing/ping", async (_req, res) => {
        res.status(200).end()
    })

    // Deeper than ping, which only says the process answers. Reports 503 while imports are stuck or
    // the S3 pool is: neither is visible from ping, yet both stop every import. Kept separate from
    // ping so a probe that restarts the pod on failure is an explicit choice of the operator.
    router.get("/edusharing/health", async (_req, res) => {
        const imports = getImportQueueStatus()
        const s3Pool = getS3PoolStatus()
        const stuck = (imports?.overdue ?? false) || (s3Pool?.stalled ?? false)
        // Informational: a cache that is still being measured is no reason to take lumi out of rotation.
        const libraryCache = packageLibraries?.store.usage()
        res.status(stuck ? 503 : 200).json({status: stuck ? 'degraded' : 'ok', imports, s3Pool, libraryCache})
    })

    return router
}

export default router
