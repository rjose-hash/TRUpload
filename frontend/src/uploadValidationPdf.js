export async function downloadUploadValidationPdf(failedGroups) {
    const { jsPDF } = await import('jspdf')
    const pdf = new jsPDF({ unit: 'mm', format: 'a4' })
    const pageWidth = pdf.internal.pageSize.getWidth()
    const pageHeight = pdf.internal.pageSize.getHeight()
    const margin = 14
    const lineHeight = 4.5
    let cursorY = margin

    function write(text, {
        fontSize = 9,
        bold = false,
        indent = 0,
        gap = 1,
        color = [0, 0, 0],
    } = {}) {
        pdf.setFont('helvetica', bold ? 'bold' : 'normal')
        pdf.setFontSize(fontSize)
        pdf.setTextColor(...color)
        const lines = pdf.splitTextToSize(
            String(text),
            pageWidth - margin * 2 - indent,
        )
        const blockHeight = lines.length * lineHeight + gap

        if (cursorY + blockHeight > pageHeight - margin) {
            pdf.addPage()
            cursorY = margin
        }

        pdf.text(lines, margin + indent, cursorY)
        cursorY += blockHeight
    }

    write('Billing upload validation errors', { fontSize: 16, bold: true, gap: 2 })
    write('File generation was blocked because one or more selected groups failed validation.', {
        fontSize: 10,
        gap: 2,
    })
    write(`Generated: ${new Date().toLocaleString()}`, { fontSize: 8, gap: 5 })

    for (const group of failedGroups) {
        write(`${group.databaseName} / ${group.routeGroupId}`, {
            fontSize: 12,
            bold: true,
            gap: 2,
        })

        for (const reason of group.groupReasons ?? []) {
            write(`Group: ${reason}`, { indent: 3 })
        }

        for (const route of group.routeValidations ?? []) {
            const failedChecks = (route.checks ?? []).filter((check) => !check.passed)
            if (!failedChecks.length) continue

            write(`Route ${route.routeId || 'unknown'} - ${route.dispatchDate || 'date missing'}`, {
                bold: true,
                indent: 3,
                gap: 1,
            })
            for (const check of failedChecks) {
                write(`${check.name}: ${check.message}`, {
                    indent: 6,
                    color: [180, 35, 24],
                })
            }
        }

        if (!(group.routeValidations ?? []).some((route) =>
            (route.checks ?? []).some((check) => !check.passed))
            && !(group.groupReasons ?? []).length) {
            write('Validation failed, but the server did not return further details.', { indent: 3 })
        }

        cursorY += 2
    }

    const timestamp = new Date().toISOString().replace(/[:.]/g, '-')
    pdf.save(`billing-validation-errors-${timestamp}.pdf`)
}
