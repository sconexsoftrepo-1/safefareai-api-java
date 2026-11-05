package com.safefare.fleet.report;

import com.lowagie.text.Document;
import com.lowagie.text.Font;
import com.lowagie.text.FontFactory;
import com.lowagie.text.PageSize;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import com.safefare.fleet.alert.AlertRepository.AlertRow;
import com.safefare.fleet.alert.AlertService;
import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.report.ReportService.ActivityDto;
import com.safefare.fleet.report.ReportService.ActivityKind;
import com.safefare.fleet.report.ReportService.MediaDto;
import com.safefare.fleet.report.ReportService.MileageDto;
import com.safefare.fleet.trip.TripService;
import com.safefare.fleet.trip.TripService.TripDto;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntFunction;

/**
 * Export to Excel / PDF / CSV (feature "Export report to Excel/PDF"). Rows come from the same services as the
 * on-screen reports, page by page, up to {@link #MAX_ROWS}. A vendor-backed report that had no vendor data says so
 * in the file title.
 */
@Service
public class ReportExportService {

    public enum ReportType { PARKING, DRIVING, MILEAGE, MEDIA, ALARMS, TRIPS, IDLE }

    public enum Format {
        CSV("text/csv", "csv"), XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx"),
        PDF("application/pdf", "pdf");

        public final String contentType;
        public final String extension;

        Format(String contentType, String extension) {
            this.contentType = contentType;
            this.extension = extension;
        }
    }

    public record Table(String title, List<String> headers, List<List<Object>> rows, boolean truncated) {
    }

    public record ExportFile(String fileName, String contentType, byte[] content) {
    }

    static final int MAX_ROWS = 5000;
    private static final int PAGE = 100;
    private static final double DEFAULT_IDLE_LITRES_PER_HOUR = 0.8;

    private final ReportService reports;
    private final AlertService alerts;
    private final TripService trips;
    private final IdleReportService idle;

    public ReportExportService(ReportService reports, AlertService alerts, TripService trips, IdleReportService idle) {
        this.reports = reports;
        this.alerts = alerts;
        this.trips = trips;
        this.idle = idle;
    }

    public ExportFile export(long tenantId, ReportType type, Format format, Instant from, Instant to, List<Long> deviceIds,
                             Integer mediaType) {
        Table table = table(tenantId, type, from, to, deviceIds, mediaType);
        String name = type.name().toLowerCase(Locale.ROOT) + "-report-" + LocalDate.now() + "." + format.extension;
        byte[] content = switch (format) {
            case CSV -> csv(table);
            case XLSX -> xlsx(table);
            case PDF -> pdf(table);
        };
        return new ExportFile(name, format.contentType, content);
    }

    Table table(long tenantId, ReportType type, Instant from, Instant to, List<Long> deviceIds, Integer mediaType) {
        String period = (from == null ? "" : from + " to ") + (to == null ? "now" : to.toString());
        return switch (type) {
            case PARKING, DRIVING -> {
                ActivityKind kind = type == ReportType.PARKING ? ActivityKind.PARKING : ActivityKind.DRIVING;
                Collected<ActivityDto> c = collect(n -> reports.activity(tenantId, kind, required(from), required(to), deviceIds, n, PAGE));
                yield new Table(title(type, period, c.info), List.of("Device", "Device ID", "Type", "Start", "End", "Duration (s)", "Duration"),
                        c.rows.stream().map(a -> row(a.deviceName(), a.terminalNo(), a.deviceType(), a.startTime(), a.endTime(),
                                a.durationSeconds(), a.durationText())).toList(), c.truncated);
            }
            case MILEAGE -> {
                Sourced<List<MileageDto>> s = reports.mileage(tenantId, required(from), required(to), deviceIds);
                List<MileageDto> list = s.data().stream().limit(MAX_ROWS).toList();
                yield new Table(title(type, period, s.info()), List.of("Device", "Device ID", "From", "To", "Distance (km)",
                        "Start odometer (km)", "End odometer (km)"),
                        list.stream().map(m -> row(m.deviceName(), m.terminalNo(), m.periodStart(), m.periodEnd(), m.distanceKm(),
                                m.startMileageKm(), m.endMileageKm())).toList(), s.data().size() > MAX_ROWS);
            }
            case MEDIA -> {
                int mt = mediaType == null ? 0 : mediaType;
                Collected<MediaDto> c = collect(n -> reports.media(tenantId, required(from), required(to), deviceIds, mt, n, PAGE));
                yield new Table(title(type, period, c.info), List.of("Device", "Device ID", "Channel", "Type", "Captured", "Latitude",
                        "Longitude", "File"),
                        c.rows.stream().map(m -> row(m.deviceName(), m.terminalNo(), m.channel(), m.mediaType() == 1 ? "Video" : "Photo",
                                m.capturedAt(), m.lat(), m.lon(), m.previewUrl() != null ? m.previewUrl() : m.filePath())).toList(),
                        c.truncated);
            }
            case ALARMS -> {
                Collected<AlertRow> c = collectLocal(n -> alerts.search(tenantId, new AlertService.SearchParams(from, to, null,
                        false, null, null, deviceIds, null, null, null, null, n, PAGE)));
                yield new Table(title(type, period, null), List.of("Time", "Device", "Device ID", "Alarm", "Kind", "Severity",
                        "Speed (km/h)", "Latitude", "Longitude", "Status", "Outcome", "Driver"),
                        c.rows.stream().map(a -> row(a.alarmTime(), a.deviceName(), a.terminalNo(), a.alarmName(), a.kind(),
                                a.severity(), a.speedKmh(), a.lat(), a.lon(), a.handlingStatus(), a.handlingOutcome(),
                                a.driverName())).toList(), c.truncated);
            }
            case TRIPS -> {
                Collected<TripDto> c = collectLocal(n -> trips.list(tenantId, from, to, single(deviceIds), null, n, PAGE));
                yield new Table(title(type, period, null), List.of("Device", "Device ID", "Driver", "Start", "End", "Distance (km)",
                        "Duration (s)", "Driving (s)", "Idle (s)", "Max speed (km/h)", "Stops", "Alarms"),
                        c.rows.stream().map(t -> row(t.deviceName(), t.terminalNo(), t.driverName(), t.startTime(), t.endTime(),
                                t.distanceKm(), t.durationSeconds(), t.drivingSeconds(), t.idleSeconds(), t.maxSpeedKmh(),
                                t.stopCount(), t.alarmCount())).toList(), c.truncated);
            }
            case IDLE -> {
                IdleReportService.IdleReport r = idle.idle(tenantId, from, to, deviceIds, DEFAULT_IDLE_LITRES_PER_HOUR);
                yield new Table(title(type, period, null), List.of("Device", "Device ID", "Trips", "Driving (s)", "Idle (s)",
                        "Idle %", "Distance (km)", "Est. idle fuel (L)"),
                        r.vehicles().stream().limit(MAX_ROWS).map(v -> row(v.deviceName(), v.terminalNo(), v.tripCount(),
                                v.drivingSeconds(), v.idleSeconds(), v.idlePercent(), v.distanceKm(), v.estimatedIdleFuelLitres()))
                                .toList(), r.vehicles().size() > MAX_ROWS);
            }
        };
    }

    // ---- collection ---------------------------------------------------------------------------------

    private record Collected<T>(List<T> rows, boolean truncated, DataSourceInfo info) {
    }

    private static <T> Collected<T> collect(IntFunction<Sourced<Page<T>>> pageFn) {
        List<T> rows = new ArrayList<>();
        DataSourceInfo info = null;
        for (int n = 1; rows.size() < MAX_ROWS; n++) {
            Sourced<Page<T>> s = pageFn.apply(n);
            info = info == null ? s.info() : info;
            rows.addAll(s.data().getContent());
            if (!s.data().hasNext() || s.data().getContent().isEmpty()) {
                return new Collected<>(rows, false, info);
            }
        }
        return new Collected<>(rows.subList(0, MAX_ROWS), true, info);
    }

    private static <T> Collected<T> collectLocal(IntFunction<Page<T>> pageFn) {
        return collect(n -> Sourced.of(pageFn.apply(n), null));
    }

    private static Instant required(Instant value) {
        if (value == null) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "from and to are required for this report");
        }
        return value;
    }

    private static Long single(List<Long> deviceIds) {
        if (deviceIds == null || deviceIds.isEmpty()) {
            return null;
        }
        if (deviceIds.size() > 1) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The trips export accepts at most one deviceId");
        }
        return deviceIds.get(0);
    }

    private static String title(ReportType type, String period, DataSourceInfo info) {
        String name = type.name().charAt(0) + type.name().substring(1).toLowerCase(Locale.ROOT) + " report (" + period + ")";
        return info != null && info.message() != null ? name + " - " + info.message() : name;
    }

    private static List<Object> row(Object... values) {
        List<Object> list = new ArrayList<>(values.length);
        for (Object v : values) {
            list.add(v);
        }
        return list;
    }

    // ---- rendering ----------------------------------------------------------------------------------

    static byte[] csv(Table t) {
        StringBuilder sb = new StringBuilder("﻿"); // BOM so Excel opens UTF-8 correctly
        sb.append(String.join(",", t.headers().stream().map(ReportExportService::csvCell).toList())).append("\r\n");
        for (List<Object> r : t.rows()) {
            sb.append(String.join(",", r.stream().map(v -> csvCell(text(v))).toList())).append("\r\n");
        }
        if (t.truncated()) {
            sb.append(csvCell("Truncated at " + MAX_ROWS + " rows; narrow the period or devices")).append("\r\n");
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static byte[] xlsx(Table t) {
        try (SXSSFWorkbook wb = new SXSSFWorkbook(200); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Report");
            CellStyle bold = wb.createCellStyle();
            org.apache.poi.ss.usermodel.Font font = wb.createFont();
            font.setBold(true);
            bold.setFont(font);
            int r = 0;
            sheet.createRow(r++).createCell(0).setCellValue(t.title());
            Row header = sheet.createRow(r++);
            for (int c = 0; c < t.headers().size(); c++) {
                header.createCell(c).setCellValue(t.headers().get(c));
                header.getCell(c).setCellStyle(bold);
            }
            for (List<Object> values : t.rows()) {
                Row row = sheet.createRow(r++);
                for (int c = 0; c < values.size(); c++) {
                    Object v = values.get(c);
                    if (v instanceof Number n) {
                        row.createCell(c).setCellValue(n.doubleValue());
                    } else {
                        row.createCell(c).setCellValue(text(v));
                    }
                }
            }
            if (t.truncated()) {
                sheet.createRow(r).createCell(0).setCellValue("Truncated at " + MAX_ROWS + " rows; narrow the period or devices");
            }
            wb.write(out);
            wb.dispose();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("XLSX generation failed", e);
        }
    }

    static byte[] pdf(Table t) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Document doc = new Document(PageSize.A4.rotate(), 24, 24, 24, 24);
        PdfWriter.getInstance(doc, out);
        doc.open();
        Font titleFont = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 12);
        Font headFont = FontFactory.getFont(FontFactory.HELVETICA_BOLD, 7);
        Font cellFont = FontFactory.getFont(FontFactory.HELVETICA, 7);
        doc.add(new Paragraph(t.title(), titleFont));
        doc.add(new Paragraph(" "));
        PdfPTable table = new PdfPTable(t.headers().size());
        table.setWidthPercentage(100);
        table.setHeaderRows(1);
        for (String h : t.headers()) {
            PdfPCell cell = new PdfPCell(new Phrase(h, headFont));
            cell.setGrayFill(0.9f);
            table.addCell(cell);
        }
        for (List<Object> r : t.rows()) {
            for (Object v : r) {
                table.addCell(new Phrase(text(v), cellFont));
            }
        }
        if (t.rows().isEmpty()) {
            PdfPCell empty = new PdfPCell(new Phrase("No data", cellFont));
            empty.setColspan(t.headers().size());
            table.addCell(empty);
        }
        doc.add(table);
        if (t.truncated()) {
            doc.add(new Paragraph("Truncated at " + MAX_ROWS + " rows; narrow the period or devices", cellFont));
        }
        doc.close();
        return out.toByteArray();
    }

    private static String text(Object v) {
        return v == null ? "" : v.toString();
    }

    /** Quotes when needed and neutralises spreadsheet formulas (CSV injection). */
    private static String csvCell(String v) {
        String s = v == null ? "" : v;
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0 && !s.matches("^-?\\d+(\\.\\d+)?$")) {
            s = "'" + s;
        }
        return s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")
                ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}
