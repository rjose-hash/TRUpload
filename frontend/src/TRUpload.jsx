import { useEffect, useRef, useState } from 'react'
import { FontAwesomeIcon } from '@fortawesome/react-fontawesome'
import { faCheck, faChevronDown, faChevronLeft, faChevronRight, faCircleUser, faCloudArrowUp, faCloud, faFile, faFolder, faHouse, faSearch, faSpinner, faTableList, faTriangleExclamation, faXmark, faUndo } from '@fortawesome/free-solid-svg-icons'
import { useNavigate } from 'react-router-dom'
import { getDatabaseRoutes, getFailedUploads, getMyWarehouses, getSuccessfulUploads, getUploadProgress, getWarehouses, preflightBillingGroups, uploadBillingGroups } from './api.js'
import { downloadUploadValidationPdf } from './uploadValidationPdf.js'

function formatDispatchDates(routes) {
    return [...new Set(routes
        .map((route) => String(route.dispatchDateTime ?? '').match(/^\d{4}-(\d{2})-(\d{2})/) )
        .filter(Boolean)
        .map(([, month, day]) => `${month}/${day}`))]
}

function createOperationId() {
    if (window.crypto?.randomUUID) return window.crypto.randomUUID()

    const bytes = new Uint8Array(16)
    window.crypto.getRandomValues(bytes)
    bytes[6] = (bytes[6] & 0x0f) | 0x40
    bytes[8] = (bytes[8] & 0x3f) | 0x80
    const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('')
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

function getUploadProgressPercent(progress) {
    if (!progress) return 0
    const stages = [progress.rtr, progress.rte, progress.mainframe]
    const fraction = stages.reduce((sum, stage) => {
        if (!stage) return sum
        if (['SUCCESS', 'FAILED', 'PARTIAL', 'SKIPPED'].includes(stage.status)) return sum + 1
        return sum + (stage.total ? Math.min(1, (stage.completed || 0) / stage.total) : 0)
    }, 0)
    return Math.round((fraction / stages.length) * 100)
}

function getUploadStageMessage(stage) {
    if (!stage) return 'Waiting'
    if (stage.status === 'IN_PROGRESS') return `Processing group ${Math.min(stage.completed + 1, stage.total)} of ${stage.total}`
    if (stage.status === 'SUCCESS') return `Complete (${stage.completed}/${stage.total} groups)`
    if (stage.status === 'FAILED') return 'Failed'
    if (stage.status === 'PARTIAL') return `Partially complete (${stage.completed}/${stage.total} groups)`
    if (stage.status === 'SKIPPED') return 'Not required'
    if (stage.status === 'UNKNOWN') return 'Status unavailable'
    return 'Waiting'
}

function formatElapsedTime(seconds) {
    const minutes = Math.floor(seconds / 60)
    const remainingSeconds = seconds % 60
    return `${minutes}:${String(remainingSeconds).padStart(2, '0')}`
}

function getUploadActivityMessage(progress, elapsedSeconds) {
    const activeStage = ['rtr', 'rte', 'mainframe']
        .find((stage) => progress?.[stage]?.status === 'IN_PROGRESS')
    const stageMessages = {
        rtr: 'RTR generation is running on the remote server.',
        rte: 'RTE conversion is running on the remote server.',
        mainframe: 'The Mainframe file is being assembled and transferred.',
    }
    const currentActivity = stageMessages[activeStage] || 'Finishing database updates and upload records.'
    return `${currentActivity} Elapsed: ${formatElapsedTime(elapsedSeconds)}. The upload is still running.`
}


function TRUpload({ username, role, onLogout }) {
    const [search, setSearch] = useState('')
    const [page, setPage] = useState(1)
    const [databaseInstances, setDatabaseInstances] = useState([])
    const [selectedDatabase, setSelectedDatabase] = useState('')
    const [billingGroups, setBillingGroups] = useState([])
    const [isLoadingGroups, setIsLoadingGroups] = useState(true)
    const [groupsError, setGroupsError] = useState('')
    const [loadAttempt, setLoadAttempt] = useState(0)
    const [selected, setSelected] = useState([])
    const [notice, setNotice] = useState('')
    const [isProfileOpen, setIsProfileOpen] = useState(false)
    const [isRteModalOpen, setIsRteModalOpen] = useState(false)
    const [isResetBillings, setIsResetBillings] = useState(false);
    const [isResetRoutingSuccessOpen, setIsResetRoutingSuccessOpen] = useState(false)
    const [rteFileName, setRteFileName] = useState('')
    const [isRteConfirmationOpen, setIsRteConfirmationOpen] = useState(false)
    const [isUploadProgressOpen, setIsUploadProgressOpen] = useState(false)
    const [uploadProgress, setUploadProgress] = useState(null)
    const [uploadProgressComplete, setUploadProgressComplete] = useState(false)
    const [uploadProgressError, setUploadProgressError] = useState('')
    const [uploadProgressNotice, setUploadProgressNotice] = useState('')
    const [uploadStartedAt, setUploadStartedAt] = useState(null)
    const [uploadElapsedSeconds, setUploadElapsedSeconds] = useState(0)
    const [isValidationPreviewOpen, setIsValidationPreviewOpen] = useState(false)
    const [isPreflighting, setIsPreflighting] = useState(false)
    const [validationProgress, setValidationProgress] = useState([])
    const [validationPdfDownloaded, setValidationPdfDownloaded] = useState(false)
    const [validationPdfError, setValidationPdfError] = useState('')
    const [uploadResult, setUploadResult] = useState(null)
    const [isShuttleWarningOpen, setIsShuttleWarningOpen] = useState(false)
    const [isFailedView, setIsFailedView] = useState(false)
    const [failedRecords, setFailedRecords] = useState([])
    const [isLoadingFailures, setIsLoadingFailures] = useState(false)
    const [failuresError, setFailuresError] = useState('')
    const [isSuccessfulView, setIsSuccessfulView] = useState(false)
    const [successfulRecords, setSuccessfulRecords] = useState([])
    const [isLoadingSuccessful, setIsLoadingSuccessful] = useState(false)
    const [successfulError, setSuccessfulError] = useState('')
    const profileMenuRef = useRef(null)
    const normalizedRole = String(role).toUpperCase()
    const isAdmin = normalizedRole === 'ADMIN'
    const menuItems = isAdmin
        ? ['Make RTE File', 'One Shuttle File', 'Load Shuttle File', 'Audit Logs', 'Account Requests', 'About']
        : ['Audit Logs', 'About']
    const pageSize = 10
    const uploadStages = [
        { key: 'rtr', label: 'RTR files created' },
        { key: 'rte', label: 'RTE files created' },
        { key: 'mainframe', label: 'Mainframe file transfer' },
    ]
    const uploadPercent = getUploadProgressPercent(uploadProgress)
    const uploadIsRunning = isUploadProgressOpen && !uploadProgressComplete
    const uploadFailedCount = uploadResult?.failedCount ?? 0
    const uploadHasFailures = Boolean(uploadProgressError) || uploadFailedCount > 0
    const hasValidationFailures = validationProgress.some((item) => item.status === 'FAILED')
    const hasValidationRequestErrors = validationProgress.some((item) => item.status === 'ERROR')

    useEffect(() => {
        let isCurrentRequest = true

        async function loadWarehouseOptions() {
            try {
                const warehouses = await (isAdmin ? getWarehouses() : getMyWarehouses())
                if (isCurrentRequest) {
                    setDatabaseInstances(Array.isArray(warehouses) ? warehouses : [])
                }
            } catch (error) {
                if (isCurrentRequest) setGroupsError(error.message || 'Could not load warehouses.')
            }
        }

        loadWarehouseOptions()
        return () => { isCurrentRequest = false }
    }, [isAdmin, loadAttempt])

    useEffect(() => {
        let isCurrentRequest = true

        async function loadSelectedDatabase() {
            if (!selectedDatabase) {
                setBillingGroups([])
                setIsLoadingGroups(false)
                return
            }

            setIsLoadingGroups(true)
            setGroupsError('')
            try {
                const instance = await getDatabaseRoutes(selectedDatabase)
                const groups = (instance?.routeGroups ?? []).map((routeGroup) => ({
                    id: `${instance.databaseName}:${routeGroup.routeGroupId}`,
                    groupId: routeGroup.routeGroupId,
                    databaseName: instance.databaseName,
                    totalOrders: routeGroup.numberOfOrders ?? 0,
                    totalStops: routeGroup.numberOfStops ?? 0,
                    totalRoutes: routeGroup.numberOfRoutes ?? 0,
                    status: routeGroup.validationErrors?.length ? 'Mismatch' : 'Un-Uploaded',
                    routes: routeGroup.routes ?? [],
                }))
                if (isCurrentRequest) setBillingGroups(groups)
            } catch (error) {
                if (isCurrentRequest) setGroupsError(error.message || 'Could not load the selected database.')
            } finally {
                if (isCurrentRequest) setIsLoadingGroups(false)
            }
        }

        loadSelectedDatabase()
        return () => { isCurrentRequest = false }
    }, [selectedDatabase, loadAttempt])

    useEffect(() => {
        if (!uploadIsRunning || uploadStartedAt === null) return undefined

        const updateElapsedTime = () => {
            setUploadElapsedSeconds(Math.floor((Date.now() - uploadStartedAt) / 1000))
        }
        updateElapsedTime()
        const intervalId = window.setInterval(updateElapsedTime, 1000)
        return () => window.clearInterval(intervalId)
    }, [uploadIsRunning, uploadStartedAt])

    const databaseOptions = [...new Set(databaseInstances.map((warehouse) => warehouse.database).filter(Boolean))].sort()
    const normalizedSearch = search.trim().toLowerCase()
    const filteredGroups = billingGroups.filter((group) =>
        (!selectedDatabase || group.databaseName === selectedDatabase)
        && (group.groupId.toLowerCase().includes(normalizedSearch)
            || group.databaseName.toLowerCase().includes(normalizedSearch)))
    
    const pageCount = Math.max(1, Math.ceil(filteredGroups.length / pageSize))
    const currentPage = Math.min(page, pageCount)
    const visibleGroups = filteredGroups.slice((currentPage - 1) * pageSize, currentPage * pageSize)
    const allVisibleSelected = visibleGroups.length > 0 && visibleGroups.every((group) => selected.includes(group.id))
    const selectedGroups = billingGroups.filter((group) => selected.includes(group.id))
    const shuttleGroups = selectedGroups.filter((group) => String(group.groupId).toUpperCase().endsWith('S'))
    const navigate = useNavigate()
    useEffect(() => {
        function closeProfileMenu(event) {
            if (!profileMenuRef.current?.contains(event.target)) {
                setIsProfileOpen(false)
            }
        }

        function closeOnEscape(event) {
            if (event.key === 'Escape') {
                setIsProfileOpen(false)
            }
        }

        document.addEventListener('mousedown', closeProfileMenu)
        document.addEventListener('keydown', closeOnEscape)
        return () => {
            document.removeEventListener('mousedown', closeProfileMenu)
            document.removeEventListener('keydown', closeOnEscape)
        }
    }, [])

    function updateSearch(value) {
        if (!selectedDatabase) return
        setSearch(value)
        setPage(1)
    }
    function toggleGroup(id) { setSelected((current) => current.includes(id) ? current.filter((item) => item !== id) : [...current, id]) }
    function toggleVisibleGroups() {
        setSelected((current) => allVisibleSelected
            ? current.filter((id) => !visibleGroups.some((group) => group.id === id))
            : [...new Set([...current, ...visibleGroups.map((group) => group.id)])])
    }
    function showNotice(message) { setNotice(message); window.setTimeout(() => setNotice(''), 3000) }
    async function uploadSelected() {
        if (!selectedGroups.length) {
            showNotice('Select at least one billing group to upload.')
            return
        }
        if (shuttleGroups.length) {
            setIsShuttleWarningOpen(true)
            return
        }
        await startValidationPreview()
    }

    async function startValidationPreview() {
        setIsShuttleWarningOpen(false)
        setIsValidationPreviewOpen(true)
        setIsPreflighting(true)
        setValidationPdfDownloaded(false)
        setValidationPdfError('')

        const groupsToCheck = selectedGroups.map((group) => ({
            id: group.id,
            databaseName: group.databaseName,
            routeGroupId: group.groupId,
            status: 'RUNNING',
            response: null,
            error: '',
        }))
        setValidationProgress(groupsToCheck)

        try {
            const responses = await preflightBillingGroups(groupsToCheck.map((group) => ({
                databaseName: group.databaseName,
                routeGroupId: group.routeGroupId,
            })))
            const checkedGroups = groupsToCheck.map((group) => {
                const response = (responses ?? []).find((item) =>
                    item.databaseName === group.databaseName
                    && item.routeGroupId === group.routeGroupId)
                return response
                    ? { ...group, status: response.valid ? 'READY' : 'FAILED', response }
                    : { ...group, status: 'ERROR', error: 'No validation result was returned for this billing group.' }
            })
            setValidationProgress(checkedGroups)

            const failedGroups = checkedGroups
                .filter((group) => group.status === 'FAILED')
                .map((group) => group.response)
            if (failedGroups.length) {
                try {
                    await downloadUploadValidationPdf(failedGroups)
                    setValidationPdfDownloaded(true)
                } catch {
                    setValidationPdfError('The validation report could not be downloaded automatically. Use the download button to try again.')
                }
            }
        } catch (preflightError) {
            setValidationProgress(groupsToCheck.map((group) => ({
                ...group,
                status: 'ERROR',
                error: preflightError.message || 'Validation request failed.',
            })))
        } finally {
            setIsPreflighting(false)
        }
    }

    async function confirmPreflightUpload() {
        if (isPreflighting || !validationProgress.length
            || validationProgress.some((item) => item.status !== 'READY')) {
            return
        }
        setIsValidationPreviewOpen(false)
        await runUpload()
    }

    async function downloadValidationReport() {
        const failedGroups = validationProgress
            .filter((group) => group.status === 'FAILED' && group.response)
            .map((group) => group.response)
        if (!failedGroups.length) return

        try {
            await downloadUploadValidationPdf(failedGroups)
            setValidationPdfDownloaded(true)
            setValidationPdfError('')
        } catch {
            setValidationPdfError('The validation report could not be downloaded. Please try again.')
        }
    }

    async function runUpload() {
        const startedAt = Date.now()
        setIsShuttleWarningOpen(false)
        setIsUploadProgressOpen(true)
        setUploadStartedAt(startedAt)
        setUploadElapsedSeconds(0)
        setUploadProgress({
            complete: false,
            rtr: { status: 'IN_PROGRESS', completed: 0, total: selectedGroups.length },
            rte: { status: 'PENDING', completed: 0, total: selectedGroups.length },
            mainframe: { status: 'PENDING', completed: 0, total: 0 },
        })
        setUploadProgressComplete(false)
        setUploadProgressError('')
        setUploadProgressNotice('')
        setUploadResult(null)
        const operationId = createOperationId()
        let requestFinished = false
        let requestError
        let result
        const uploadRequest = uploadBillingGroups(
            selectedGroups.map(({ databaseName, groupId }) => ({ databaseName, routeGroupId: groupId })),
            operationId,
        ).then((response) => {
            result = response
            requestFinished = true
        }).catch((error) => {
            requestError = error
            requestFinished = true
        })

        try {
            while (!requestFinished) {
                await new Promise((resolve) => window.setTimeout(resolve, 750))
                try {
                    setUploadProgress(await getUploadProgress(operationId))
                    setUploadProgressNotice('')
                } catch {
                    setUploadProgressNotice('Live progress is temporarily unavailable. The upload is continuing.')
                }
            }
            await uploadRequest
            if (requestError) throw requestError

            try {
                setUploadProgress(await getUploadProgress(operationId))
            } catch {
                setUploadProgressNotice('Final progress details could not be refreshed.')
            }
            setUploadResult(result)
            const successfulIds = new Set(selectedGroups
                .filter((group) => {
                    const groupResults = (result.results ?? []).filter((record) =>
                        record.databaseName === group.databaseName
                        && record.routeGroupId.replace(/wave$/i, '') === group.groupId.replace(/wave$/i, ''))
                    return groupResults.length > 0
                        && groupResults.every((record) => record.status === 'File Transfered To Mainframe')
                })
                .map((group) => group.id))
            setBillingGroups((current) => current.filter((group) => !successfulIds.has(group.id)))
            setSelected((current) => current.filter((id) => !successfulIds.has(id)))
            setUploadProgressComplete(true)
            setUploadProgress((current) => current ? { ...current, complete: true } : current)
        } catch {
            setUploadProgressError(`The upload could not be completed. Contact support with reference ${operationId}.`)
            setUploadProgressComplete(true)
            setUploadProgress((current) => current ? {
                ...current,
                complete: true,
                rtr: ['IN_PROGRESS', 'PENDING'].includes(current.rtr?.status)
                    ? { ...current.rtr, status: 'UNKNOWN' }
                    : current.rtr,
                rte: ['IN_PROGRESS', 'PENDING'].includes(current.rte?.status)
                    ? { ...current.rte, status: 'UNKNOWN' }
                    : current.rte,
                mainframe: ['IN_PROGRESS', 'PENDING'].includes(current.mainframe?.status)
                    ? { ...current.mainframe, status: 'UNKNOWN' }
                    : current.mainframe,
            } : current)
        }
    }

    async function openFailedRecords() {
        setIsFailedView(true)
        setIsSuccessfulView(false)
        setIsLoadingFailures(true)
        setFailuresError('')
        try {
            const records = await getFailedUploads()
            setFailedRecords(Array.isArray(records) ? records : [])
        } catch (error) {
            setFailuresError(error.message || 'Could not load failed upload records.')
        } finally {
            setIsLoadingFailures(false)
        }
    }

    async function openSuccessfulRecords() {
        setIsSuccessfulView(true)
        setIsFailedView(false)
        setIsLoadingSuccessful(true)
        setSuccessfulError('')
        try {
            const records = await getSuccessfulUploads()
            setSuccessfulRecords(Array.isArray(records) ? records : [])
        } catch (error) {
            setSuccessfulError(error.message || 'Could not load uploaded records.')
        } finally {
            setIsLoadingSuccessful(false)
        }
    }

    function confirmResetBillings() {
        setSearch('')
        setPage(1)
        setSelected([])
        setIsResetBillings(false)
        setIsResetRoutingSuccessOpen(true)
        window.setTimeout(() => setIsResetRoutingSuccessOpen(false), 1800)
    }

    function resetRouting() {
        setIsResetBillings(true)
    }

    function changePage(nextPage) {
        setPage(Math.min(Math.max(nextPage, 1), pageCount))
        setSelected([])
    }

    function handleMenuItem(item) {
        setIsProfileOpen(false)
        if (item === 'Make RTE File') {
            setRteFileName('')
            setIsRteModalOpen(true)
            return
        }
        if (item === 'Audit Logs') {
            navigate('/audit-logs')
            return
        }
        if (item === 'Account Requests') {
            navigate('/admin/account-requests')
            return
        }
        showNotice(`${item} selected.`)
    }

    function submitRteFile(event) {
        event.preventDefault()
        const fileName = rteFileName.trim()
        setIsRteModalOpen(false)
        setIsRteConfirmationOpen(true)
        setRteFileName('')
        window.setTimeout(() => setIsRteConfirmationOpen(false), 1600)
        showNotice(`RTE file ${fileName} submitted.`)
    }

    return (
        <main className={`upload-page ${isAdmin ? 'admin-upload-page' : 'user-upload-page'}`}>
            <header className="upload-header d-flex align-items-center">
                <div className="upload-brand">TR<span>UPLOAD</span></div>
                <div className="upload-nav"><FontAwesomeIcon className="nav-home" icon={faHouse} /><span>TR Upload</span></div>
                <div className="account-controls d-flex align-items-center ms-auto" ref={profileMenuRef}>
                    <span className="environment-pill"><i /> DEV</span>
                    <button
                        className="profile-toggle"
                        type="button"
                        onClick={() => setIsProfileOpen((open) => !open)}
                        aria-expanded={isProfileOpen}
                        aria-haspopup="menu"
                        aria-label={`${username || 'User'} profile menu`}
                        title={username || 'User'}
                    >
                        <FontAwesomeIcon className="user-avatar" icon={faCircleUser} />
                        <FontAwesomeIcon className="profile-chevron" icon={faChevronDown} />
                    </button>
                    {isProfileOpen && <div className="profile-dropdown" role="menu">
                        <div className="profile-role" role="presentation">{isAdmin ? 'Admin' : 'User'}</div>
                        {menuItems.map((item) => <button className="profile-action" type="button" role="menuitem" key={item} onClick={() => handleMenuItem(item)}>{item}</button>)}
                        <button className="profile-action profile-logout" type="button" role="menuitem" onClick={onLogout}>Logout</button>
                    </div>}
                </div>
            </header>
            <div className="upload-layout container-fluid row g-4">
                <section className="upload-content">
                    <div className="workspace-heading d-flex align-items-center">
                        <div className="cloud-icon"><FontAwesomeIcon icon={faCloud} /></div>
                        <div><h1 style={{ color: isAdmin ? '#12263e' : '#fff' }}>TR Upload</h1><p style={{ color: isAdmin ? '#12263e' : '#fff' }}>Select a source database and choose the billing group(s) to upload.</p></div>
                    </div>
                    <div className="workspace-toolbar d-flex flex-wrap align-items-end gap-3">
                        <label className="source-select"><span>Source Database</span><select value={selectedDatabase} onChange={(event) => { setSelectedDatabase(event.target.value); setPage(1); setSelected([]); setSearch('') }} aria-label="Select source database"><option value="">Select Database</option>{databaseOptions.map((database) => <option value={database} key={database}>{database}</option>)}</select></label>
                        <label className={`billing-search${selectedDatabase ? '' : ' is-disabled'}`}><FontAwesomeIcon icon={faSearch} /><input value={search} onChange={(event) => updateSearch(event.target.value)} disabled={!selectedDatabase} placeholder={selectedDatabase ? 'Search billing group name or number...' : 'Select a database to search'} aria-label="Search billing groups" />{search && <button type="button" onClick={() => updateSearch('')} disabled={!selectedDatabase} aria-label="Clear search"><FontAwesomeIcon icon={faXmark} /></button>}</label>
                        <button className="upload-action" type="button" onClick={uploadSelected}><FontAwesomeIcon icon={faCloudArrowUp} /> Upload Selected Billings</button>
                        <button className="reset-action" type="button" onClick={resetRouting}><FontAwesomeIcon icon={faUndo} /> Reset Routing</button>
                    </div>
                    <section className="billing-panel">
                        <div className="billing-heading d-flex align-items-center justify-content-between">
                            <div className="billing-heading-title"><h2><FontAwesomeIcon icon={isFailedView ? faTriangleExclamation : faTableList} /> {isFailedView ? 'Upload Failed Records' : isSuccessfulView ? 'Uploaded Records' : 'Active Billings'}</h2></div>
                            <div className="billing-heading-actions">
                                <button className={!isFailedView && !isSuccessfulView ? 'selected' : ''} type="button" onClick={() => { setIsFailedView(false); setIsSuccessfulView(false) }}>Active Billings</button>
                                <button className={isSuccessfulView ? 'selected' : ''} type="button" onClick={openSuccessfulRecords}>Uploaded Records</button>
                                <button className={isFailedView ? 'selected' : ''} type="button" onClick={openFailedRecords}>Upload Failed Records</button>
                                {!isFailedView && !isSuccessfulView && <span className="billing-count">{selected.length} selected</span>}
                            </div>
                        </div>
                        {isFailedView ? <div className="failed-records-list">
                            {isLoadingFailures && <p className="empty-state"><FontAwesomeIcon icon={faSpinner} spin /> Loading failed records...</p>}
                            {!isLoadingFailures && failuresError && <div className="empty-state api-error-state"><p>{failuresError}</p><button type="button" onClick={openFailedRecords}>Retry</button></div>}
                            {!isLoadingFailures && !failuresError && !failedRecords.length && <p className="empty-state">No failed upload records.</p>}
                            {!isLoadingFailures && !failuresError && failedRecords.length > 0 && <div className="failed-records-table-wrap"><table className="failed-records-table">
                                <thead><tr><th>Database</th><th>Group ID</th><th>Route ID</th><th>Dispatch date - MM/DD</th><th>Failure reason</th><th>Attempted</th></tr></thead>
                                <tbody>{failedRecords.map((record) => <tr key={record.id}>
                                    <td>{record.databaseName}</td><td>{record.routeGroupId}</td><td>{record.routeId || '—'}</td>
                                    <td>{record.dispatchDate || '—'}</td><td>{record.failureReason}</td>
                                    <td>{record.attemptedAt ? new Date(record.attemptedAt).toLocaleString() : '—'}</td>
                                </tr>)}</tbody>
                            </table></div>}
                        </div> : isSuccessfulView ? <div className="failed-records-list">
                            {isLoadingSuccessful && <p className="empty-state"><FontAwesomeIcon icon={faSpinner} spin /> Loading uploaded records...</p>}
                            {!isLoadingSuccessful && successfulError && <div className="empty-state api-error-state"><p>{successfulError}</p><button type="button" onClick={openSuccessfulRecords}>Retry</button></div>}
                            {!isLoadingSuccessful && !successfulError && !successfulRecords.length && <p className="empty-state">No successful upload records.</p>}
                            {!isLoadingSuccessful && !successfulError && successfulRecords.length > 0 && <div className="failed-records-table-wrap"><table className="failed-records-table">
                                <thead><tr><th>Database</th><th>Group ID</th><th>Route ID</th><th>Dispatch date</th><th>Uploaded at</th><th>Uploaded by</th><th>Warnings</th></tr></thead>
                                <tbody>{successfulRecords.map((record) => <tr key={record.id}>
                                    <td>{record.databaseName}</td><td>{record.routeGroupId}</td><td>{record.routeId || '—'}</td>
                                    <td>{record.dispatchDate || '—'}</td>
                                    <td>{record.uploadedAt ? new Date(record.uploadedAt).toLocaleString() : '—'}</td>
                                    <td>{record.uploadedBy || '—'}</td><td>{record.warnings || '—'}</td>
                                </tr>)}</tbody>
                            </table></div>}
                        </div> : <>
                        <div className="billing-list">
                            <div className="billing-list-header row align-items-center g-0 px-3 py-2">
                                <div className="col-auto billing-select-column"><input type="checkbox" checked={allVisibleSelected} onChange={toggleVisibleGroups} aria-label="Select visible billing groups" /></div>
                                <div className="col billing-name-column">Group ID</div>
                                <div className="col-2 col-lg-2 billing-value-column">Total Routes</div>
                                <div className="col-1 col-lg-1 billing-value-column">Total Orders</div>
                                <div className="col-1 col-lg-1 billing-value-column">Total Stops</div>
                                <div className="col-1 col-lg-1 billing-value-column">Dispatch Date - MM/DD</div>
                                <div className="col-2 col-lg-2 billing-value-column">Database</div>
                                <div className="col-2 col-lg-2 billing-value-column">Status</div>
                            </div>
                            {visibleGroups.map((group) => <label
                                    className="billing-list-row row align-items-center g-0 px-3 py-2"
                                    key={group.id}
                                >
                                <div className="col-auto billing-select-column"><input type="checkbox" checked={selected.includes(group.id)} onChange={() => toggleGroup(group.id)} aria-label={`Select ${group.groupId}`} /></div>
                                <div className="col billing-name-column d-flex align-items-center gap-3"><span className="folder-icon"><FontAwesomeIcon icon={faFolder} /></span>
                                    <strong>{group.groupId}</strong>
                                </div>
                                <div className="col-2 col-lg-2 billing-value-column">{group.totalRoutes}</div>
                                <div className="col-1 col-lg-1 billing-value-column">{group.totalOrders}</div>
                                <div className="col-1 col-lg-1 billing-value-column">{group.totalStops}</div>
                                <div className="col-1 col-lg-1 billing-value-column" title={formatDispatchDates(group.routes).join(', ') || 'No dispatch date'}>{formatDispatchDates(group.routes).join(', ') || '—'}</div>
                                <div className="col-2 col-lg-2 billing-value-column"><span className="database-name-pill">{group.databaseName}</span></div>
                                <div className="col-2 col-lg-2 billing-value-column"><span className={`status-pill ${group.status === 'Validation Failed' ? 'status-pill-error' : ''}`}>{group.status}</span></div>
                            </label>)}
                            {isLoadingGroups && <p className="empty-state"><FontAwesomeIcon icon={faSpinner} spin /> Loading database instances...</p>}
                            {!isLoadingGroups && groupsError && <div className="empty-state api-error-state"><p>{groupsError}</p><button type="button" onClick={() => setLoadAttempt((attempt) => attempt + 1)}>Retry</button></div>}
                            {!isLoadingGroups && !groupsError && !visibleGroups.length && <p className="empty-state">{!selectedDatabase ? 'Select a source database to view billing groups.' : billingGroups.length ? 'No groups match your search.' : 'No database instances were returned.'}</p>}
                        </div>
                        <div className="billing-footer d-flex align-items-center justify-content-between"><span>Showing {visibleGroups.length ? (currentPage - 1) * pageSize + 1 : 0}-{Math.min(currentPage * pageSize, filteredGroups.length)} of {filteredGroups.length} billing groups</span><div className="pagination d-flex align-items-center gap-2" aria-label="Billing group pages"><button type="button" onClick={() => changePage(currentPage - 1)} disabled={currentPage === 1} aria-label="Previous page"><FontAwesomeIcon icon={faChevronLeft} /></button>{Array.from({ length: pageCount }, (_, index) => index + 1).slice(0, 4).map((number) => <button className={number === currentPage ? 'active' : ''} type="button" key={number} onClick={() => changePage(number)}>{number}</button>)}<button type="button" onClick={() => changePage(currentPage + 1)} disabled={currentPage === pageCount} aria-label="Next page"><FontAwesomeIcon icon={faChevronRight} /></button></div></div>
                        </>}
                    </section>
                </section>
                {/* {isAdmin && <aside className="admin-panel col-lg-4 col-xl-3"><button className="settings-button" type="button" aria-label="Settings"><FontAwesomeIcon icon={faGear} /></button><div className="admin-menu"><button className="admin-menu-title" type="button"><FontAwesomeIcon icon={faServer} /> Admin Functions <b><FontAwesomeIcon icon={faChevronDown} /></b></button>{['Make RTE File', 'One Shuttle File', 'Load Shuttle File', 'Commands', 'View Logs', 'Admin'].map((action) => <button className="admin-action" type="button" key={action} onClick={() => showNotice(`${action} selected.`)}><FontAwesomeIcon icon={faServer} />{action}<b><FontAwesomeIcon icon={faChevronRight} /></b></button>)}</div></aside>} */}
            </div>
            {notice && <div className="toast-message" role="status">{notice}</div>}
            {isShuttleWarningOpen && <div className="modal-backdrop-custom" role="presentation">
                <section className="action-modal shuttle-warning-modal" role="dialog" aria-modal="true" aria-labelledby="shuttle-warning-title">
                    <div className="action-modal-header"><div className="action-modal-icon shuttle-warning-icon"><FontAwesomeIcon icon={faTriangleExclamation} /></div></div>
                    <h2 id="shuttle-warning-title">Shuttle delivery warning</h2>
                    <p>
                        These billing groups are marked for warehouse delivery rather than store delivery.
                        They can still proceed with file generation.
                    </p>
                    <ul className="shuttle-warning-list">{shuttleGroups.map((group) => <li key={group.id}><strong>{group.databaseName} / {group.groupId}</strong><span>{group.routes.length ? group.routes.map((route) => `${route.routeId} · ${String(route.dispatchDateTime || 'Date unavailable').slice(0, 10)}`).join(' | ') : `${group.totalRoutes} routes · ${group.totalOrders} orders · ${group.totalStops} stops`}</span></li>)}</ul>
                    <div className="action-modal-footer">
                        <button className="modal-secondary-button" type="button" onClick={() => setIsShuttleWarningOpen(false)}>Cancel</button>
                        <button className="modal-primary-button" type="button" onClick={startValidationPreview}>Continue to validation</button>
                    </div>
                </section>
            </div>}
            {isValidationPreviewOpen && <div className="upload-progress-backdrop validation-preview-backdrop" role="dialog" aria-modal="true" aria-labelledby="validation-preview-title">
                <section className="upload-progress-modal validation-preview-modal">
                    <div className="validation-preview-heading">
                        <div>
                            <p>{isPreflighting ? 'VALIDATION CHECK' : hasValidationFailures ? 'UPLOAD BLOCKED' : 'READY FOR REVIEW'}</p>
                            <h2 id="validation-preview-title">{isPreflighting ? 'Validating selected billings' : hasValidationFailures ? 'Validation failed' : hasValidationRequestErrors ? 'Validation unavailable' : 'Review before upload'}</h2>
                        </div>
                        {isPreflighting && <FontAwesomeIcon className="validation-spinner" icon={faSpinner} spin />}
                    </div>
                    <p className="validation-preview-caption">
                        {isPreflighting
                            ? 'Checking every selected group before any files can be generated.'
                            : hasValidationFailures
                                ? validationPdfDownloaded
                                    ? 'No files were generated. The failed validation attempt was recorded, and the PDF report was downloaded.'
                                    : validationPdfError
                                        ? 'No files were generated. The failed validation attempt was recorded, but the PDF could not be downloaded automatically.'
                                        : 'No files were generated. The failed validation attempt was recorded.'
                                : hasValidationRequestErrors
                                    ? 'Validation could not be completed. File generation is blocked until validation succeeds.'
                                    : 'All selected groups passed preflight. You can now generate the files.'}
                    </p>
                    <div className="validation-group-list">
                        {validationProgress.map((item) => <article className={`validation-group-row validation-${item.status.toLowerCase()}`} key={item.id}>
                            <div className="validation-group-summary">
                                <span className="validation-state-icon">
                                    {item.status === 'RUNNING' ? <FontAwesomeIcon icon={faSpinner} spin /> : item.status === 'READY' ? <FontAwesomeIcon icon={faCheck} /> : item.status === 'FAILED' || item.status === 'ERROR' ? <FontAwesomeIcon icon={faTriangleExclamation} /> : null}
                                </span>
                                <span><strong>{item.databaseName} / {item.routeGroupId}</strong><small>{item.status === 'RUNNING' ? 'Checking routes and duplicates...' : item.status === 'WAITING' ? 'Waiting' : item.status === 'READY' ? `${item.response?.routeCount ?? 0} routes ready` : item.status === 'ERROR' ? item.error : `${item.response?.routeCount ?? 0} routes need attention`}</small></span>
                                <b>{item.status}</b>
                            </div>
                            {item.response?.groupReasons?.map((reason) => <p className="validation-route-reason" key={reason}>{reason}</p>)}
                            {item.response?.routeValidations?.map((route) => <div className="validation-route-detail" key={`${route.routeId}-${route.dispatchDate}`}>
                                <strong>Route {route.routeId || 'unknown'} · {route.dispatchDate || 'date missing'}</strong>
                                <ul>{route.checks.map((check) => <li className={check.passed ? 'passed' : 'failed'} key={check.name}>
                                    <FontAwesomeIcon icon={check.passed ? faCheck : faTriangleExclamation} />
                                    <span><b>{check.name}:</b> {check.message}</span>
                                </li>)}</ul>
                            </div>)}
                        </article>)}
                    </div>
                    {validationPdfError && <p className="validation-pdf-error" role="alert">{validationPdfError}</p>}
                    {hasValidationFailures && validationPdfDownloaded && <p className="validation-pdf-status" role="status">Validation PDF downloaded.</p>}
                    <div className="action-modal-footer validation-preview-footer">
                        <button className="modal-secondary-button" type="button" disabled={isPreflighting} onClick={() => setIsValidationPreviewOpen(false)}>Cancel</button>
                        {hasValidationFailures
                            ? <button className="modal-primary-button" type="button" onClick={downloadValidationReport}>Download validation PDF</button>
                            : hasValidationRequestErrors
                                ? <button className="modal-primary-button" type="button" disabled={isPreflighting} onClick={startValidationPreview}>Retry validation</button>
                                : <button className="modal-primary-button" type="button" disabled={isPreflighting || !validationProgress.length} onClick={confirmPreflightUpload}>
                                    {isPreflighting ? 'Validating...' : 'Generate files'}
                                </button>}
                    </div>
                </section>
            </div>}
            {isUploadProgressOpen && <div className="upload-progress-backdrop" role="dialog" aria-modal="true" aria-labelledby="upload-progress-title">
                <section className="upload-progress-modal upload-live-progress">
                    <h2 id="upload-progress-title">
                        {uploadProgressComplete
                            ? uploadProgressError
                                ? 'Upload could not be completed'
                                : uploadProgress?.mainframe?.status === 'FAILED' || uploadProgress?.mainframe?.status === 'PARTIAL'
                                    ? 'Mainframe transfer failed'
                                    : uploadHasFailures ? 'Upload completed with failures' : 'Mainframe transfer successful'
                            : 'Uploading billing groups'}
                    </h2>
                    <div className="upload-progress-meter">
                        <div
                            className={`upload-progress-meter-track${uploadIsRunning ? ' is-active' : ''}`}
                            role="progressbar"
                            aria-label="Billing upload progress"
                            aria-valuemin="0"
                            aria-valuemax="100"
                            aria-valuenow={uploadIsRunning && uploadPercent === 0 ? undefined : uploadPercent}
                            aria-valuetext={uploadIsRunning
                                ? `${uploadPercent}% of known stages complete; ${formatElapsedTime(uploadElapsedSeconds)} elapsed`
                                : `${uploadPercent}%`}
                        >
                            <span style={{ width: `${uploadPercent}%` }} />
                        </div>
                        <strong>{uploadIsRunning && uploadPercent === 0 ? 'Working' : `${uploadPercent}%`}</strong>
                    </div>
                    <ol className="upload-progress-steps" aria-live="polite">
                        {uploadStages.map(({ key, label }) => {
                            const stage = uploadProgress?.[key]
                            const status = stage?.status ?? 'PENDING'
                            const failed = status === 'FAILED' || status === 'PARTIAL'
                            const complete = status === 'SUCCESS' || status === 'SKIPPED'
                            const icon = failed ? faTriangleExclamation : complete ? faCheck : status === 'IN_PROGRESS' ? faSpinner : faCloud
                            return <li className={`upload-progress-step status-${status.toLowerCase()}`} key={key}>
                                <span className="upload-progress-step-icon" aria-hidden="true">
                                    <FontAwesomeIcon icon={icon} spin={status === 'IN_PROGRESS'} />
                                </span>
                                <span className="upload-progress-step-copy">
                                    <strong>{label}</strong>
                                    <small>{getUploadStageMessage(stage)}</small>
                                </span>
                            </li>
                        })}
                    </ol>
                    {!uploadProgressComplete && <p className="upload-progress-message" role="status">
                        {uploadProgressNotice || getUploadActivityMessage(uploadProgress, uploadElapsedSeconds)}
                    </p>}
                    {uploadProgressComplete && <div className="upload-progress-outcome" role="status">
                        <p>
                            {uploadProgressError
                                ? uploadProgressError
                                : uploadProgress?.mainframe?.status === 'FAILED' || uploadProgress?.mainframe?.status === 'PARTIAL'
                                    ? 'The Mainframe transfer failed. Affected billing records were not uploaded. Review Failed Upload Records for the standard failure status.'
                                    : uploadFailedCount > 0
                                        ? `${uploadFailedCount} route record(s) could not be processed. Review Failed Upload Records for details.`
                                        : 'The Mainframe file was transferred successfully and the billing records were uploaded.'}
                        </p>
                        <div className="action-modal-footer">
                            {(uploadFailedCount > 0 || uploadProgressError) && <button className="modal-secondary-button" type="button" onClick={async () => {
                                setIsUploadProgressOpen(false)
                                await openFailedRecords()
                            }}>View failed records</button>}
                            <button className="modal-primary-button" type="button" onClick={() => setIsUploadProgressOpen(false)}>Close</button>
                        </div>
                    </div>}
                </section>
            </div>}
            {isRteModalOpen && <div className="modal-backdrop-custom" role="presentation">
                <section className="action-modal" role="dialog" aria-modal="true" aria-labelledby="rte-modal-title">
                    <div className="action-modal-header">
                        <div className="action-modal-icon"><FontAwesomeIcon icon={faFile} /></div>
                        <button className="modal-close-button" type="button" onClick={() => setIsRteModalOpen(false)} aria-label="Close Make RTE File dialog"><FontAwesomeIcon icon={faXmark} /></button>
                    </div>
                    <h2 id="rte-modal-title">Make RTE File</h2>
                    <p>Enter a billing group name for the file.</p>
                    <form onSubmit={submitRteFile}>
                        <label className="modal-field-label" htmlFor="rte-file-name">Billing group name</label>
                        <input className="form-control" id="rte-file-name" type="text" value={rteFileName} onChange={(event) => setRteFileName(event.target.value)} placeholder="Example: billing-group.rte" autoFocus required />
                        <div className="action-modal-footer">
                            <button className="modal-secondary-button" type="button" onClick={() => setIsRteModalOpen(false)}>Cancel</button>
                            <button className="modal-primary-button" type="submit">Submit</button>
                        </div>
                    </form>
                </section>
            </div>}
            {isResetBillings && <div className="modal-backdrop-custom" role="presentation">
                <section className="action-modal" role="dialog" aria-modal="true" aria-labelledby="rte-modal-title">
                    <div className="action-modal-header">
                        <div className="action-modal-icon"><FontAwesomeIcon icon={faFile} /></div>
                        <button className="modal-close-button" type="button" onClick={() => setIsResetBillings(false)} aria-label="Close Reset Billings dialog"><FontAwesomeIcon icon={faXmark} /></button>
                    </div>
                    <h2 id="reset-routing-title">Reset Routing</h2>
                    <p>Are you sure you want to reset routing for the active billings?</p>
                    <div className="action-modal-footer">
                        <button className="modal-secondary-button" type="button" onClick={() => setIsResetBillings(false)}>Cancel</button>
                        <button className="modal-primary-button" type="button" onClick={confirmResetBillings}>Confirm Reset</button>
                    </div>
                </section>
            </div>}
            {isResetRoutingSuccessOpen && <div className="modal-backdrop-custom confirmation-backdrop" role="presentation">
                <section className="confirmation-modal" role="status" aria-live="polite">
                    <div className="confirmation-icon">✓</div>
                    <h2>Resetting Routing Successfully</h2>
                </section>
            </div>}
            {isRteConfirmationOpen && <div className="modal-backdrop-custom confirmation-backdrop" role="presentation">
                <section className="confirmation-modal" role="status" aria-live="polite">
                    <div className="confirmation-icon">✓</div>
                    <h2>Action completed</h2>
                    <p>The RTE file request was submitted successfully.</p>
                </section>
            </div>}
        </main>
    )
}

export default TRUpload
