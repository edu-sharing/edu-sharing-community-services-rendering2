import assert from 'node:assert/strict'
import {test} from 'node:test'
import {AggregateH5pError, H5pError} from '@lumieducation/h5p-server'
import {importErrorBody, importErrorStatus} from '../src/importErrors'
import {ImportDeadlineError} from '../src/importQueue'

/** What PackageValidator throws: an aggregate with status 400 holding the individual findings. */
const validation = (...ids: string[]) => {
    const error = new AggregateH5pError('package-validation-failed', {}, 400, undefined, 'VALIDATION_FAILED')
    ids.forEach(id => error.addError(new H5pError(id, {})))
    return error
}

test('a package over a size limit is 413', () => {
    assert.equal(importErrorStatus(validation('total-size-too-large')), 413)
    assert.equal(importErrorStatus(validation('file-size-too-large')), 413)
    assert.equal(importErrorStatus(validation('not-in-whitelist', 'total-size-too-large')), 413)
})

test('any other validation finding is 422', () => {
    assert.equal(importErrorStatus(validation('not-in-whitelist')), 422)
    assert.equal(importErrorStatus(validation('invalid-library-name', 'api-version-unsupported')), 422)
})

test('errors keep the client error status the library chose, and fall back to 500 otherwise', () => {
    assert.equal(importErrorStatus(new H5pError('unable-to-unzip', {}, 400)), 400)
    assert.equal(importErrorStatus(new H5pError('mongo-s3-content-storage:filename-too-long', {}, 400)), 400)
    assert.equal(importErrorStatus(new H5pError('error-generating-unique-content-filename', {}, 500)), 500)
    assert.equal(importErrorStatus(new H5pError('import-package-no-id-assigned')), 500)
})

test('the deadline, a full disk and lock timeouts have their own statuses', () => {
    assert.equal(importErrorStatus(new ImportDeadlineError(1000)), 504)
    assert.equal(importErrorStatus(Object.assign(new Error('no space left on device'), {code: 'ENOSPC'})), 507)
    assert.equal(importErrorStatus(new Error('timeout')), 503)
    assert.equal(importErrorStatus(new Error('occupation-time-exceeded')), 503)
    assert.equal(importErrorStatus(new H5pError('server:install-library-lock-timeout', {})), 503)
})

test('anything unknown is 500', () => {
    assert.equal(importErrorStatus(new Error('boom')), 500)
    assert.equal(importErrorStatus('a string'), 500)
    assert.equal(importErrorStatus(undefined), 500)
})

/** An aggregate holding findings with replacements. */
const aggregate = (...findings: Array<[string, Record<string, string>]>) => {
    const error = new AggregateH5pError('package-validation-failed', {}, 400, undefined, 'VALIDATION_FAILED')
    findings.forEach(([id, replacements]) => error.addError(new H5pError(id, replacements)))
    return error
}

test('the body names the findings of the validator', () => {
    const error = aggregate(['missing-required-library', {library: 'H5P.InteractiveVideo-1.26'}])

    assert.deepEqual(importErrorBody(error), {
        message: error.message,
        errorId: 'package-validation-failed',
        findings: [{errorId: 'missing-required-library', replacements: {library: 'H5P.InteractiveVideo-1.26'}}]
    })
})

test('the list of allowed extensions is left out of the findings', () => {
    const error = aggregate(['not-in-whitelist', {filename: 'content/images/a.svg', 'files-allowed': 'json png'}])

    assert.deepEqual(importErrorBody(error).findings,
        [{errorId: 'not-in-whitelist', replacements: {filename: 'content/images/a.svg'}}])
    // the error itself is not modified
    assert.equal((error.getErrors()[0].replacements as Record<string, string>)['files-allowed'], 'json png')
})

test('the number of findings is capped', () => {
    const ids = Array.from({length: 30}, (): [string, Record<string, string>] => ['not-in-whitelist', {}])

    assert.equal(importErrorBody(aggregate(...ids)).findings.length, 20)
})

test('an error without findings has its id and message only', () => {
    const error = new H5pError('unable-to-unzip', {}, 400)

    assert.deepEqual(importErrorBody(error), {message: error.message, errorId: 'unable-to-unzip', findings: []})
})

test('an error that is not from the library has its message only', () => {
    assert.deepEqual(importErrorBody(new Error('boom')), {message: 'boom', findings: []})
})

test('garbage does not make the body fail', () => {
    for (const garbage of [undefined, null, 42, {}, Object.create(null)]) {
        assert.deepEqual(importErrorBody(garbage), {message: 'unknown error', findings: []})
    }
    assert.deepEqual(importErrorBody('a string'), {message: 'a string', findings: []})
    const odd = Object.assign(new H5pError('package-validation-failed'), {errors: [null, 'x', {errorId: 1}]})
    assert.deepEqual(importErrorBody(odd).findings, [])
})
