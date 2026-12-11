package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestMeasureAPIOffline(t *testing.T) {
	for _, cached := range []bool{false, true} {
		name := "without cache"
		if cached {
			name = "with cache"
		}
		t.Run(name, func(t *testing.T) {
			api, store, _ := newDeviceAdminAPI(t)
			store.UpsertFromRegister("dev-1", "手机", "")
			if cached {
				store.ApplyReport("dev-1", "手机", &Report{Timestamp: nowMs(), Payload: ReportPayload{BatteryLevel: 73}})
			}
			rec := httptest.NewRecorder()
			req := httptest.NewRequest(http.MethodPost, "/measure", strings.NewReader(`{"device":"dev-1","measure":"heart_rate"}`))
			api.handleMeasure(rec, req)
			var resp struct {
				OK         bool    `json:"ok"`
				Error      string  `json:"error"`
				DataSource string  `json:"data_source"`
				Report     *Report `json:"report"`
			}
			if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
				t.Fatal(err)
			}
			if rec.Code != http.StatusOK || resp.OK || resp.Error == "" || resp.DataSource != "cache" {
				t.Fatalf("unexpected offline response: status=%d body=%s", rec.Code, rec.Body.String())
			}
			if cached && (resp.Report == nil || resp.Report.Payload.BatteryLevel != 73) {
				t.Fatalf("cached report lost: %+v", resp.Report)
			}
			if !cached && resp.Report != nil {
				t.Fatalf("unexpected report: %+v", resp.Report)
			}
		})
	}
}

func TestMeasureErrorAssociation(t *testing.T) {
	for _, tc := range []struct {
		name      string
		connID    string
		deviceID  string
		requestID string
		reason    string
		wantError bool
	}{
		{"matching", "dev-1", "dev-1", "req-1", "measure heart_rate", true},
		{"implicit device", "dev-1", "", "req-1", "measure heart_rate", true},
		{"wrong connection", "dev-2", "", "req-1", "measure heart_rate", false},
		{"spoofed device", "dev-2", "dev-1", "req-1", "measure heart_rate", false},
		{"wrong message device", "dev-1", "dev-2", "req-1", "measure heart_rate", false},
		{"wrong request", "dev-1", "dev-1", "req-2", "measure heart_rate", false},
		{"missing request", "dev-1", "dev-1", "", "measure heart_rate", false},
		{"report request", "dev-1", "dev-1", "req-1", "plugin fresh query", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			_, _, hub := newDeviceAdminAPI(t)
			p := &pendingRequest{deviceID: "dev-1", reason: tc.reason, ch: make(chan *Report, 1), errCh: make(chan error, 1)}
			hub.pending["req-1"] = p
			var msg deviceMsg
			if err := json.Unmarshal([]byte(`{"type":"measure_error","error":"手表未连接"}`), &msg); err != nil {
				t.Fatal(err)
			}
			msg.DeviceID, msg.RequestID = tc.deviceID, tc.requestID
			hub.handleDeviceMessage(&DeviceConn{DeviceID: tc.connID}, &msg)
			select {
			case err := <-p.errCh:
				if !tc.wantError || err.Error() != "手表未连接" {
					t.Fatalf("unexpected error: %v", err)
				}
			default:
				if tc.wantError {
					t.Fatal("matching measurement error was not forwarded")
				}
			}
		})
	}
}

func TestMeasureAPIResponse(t *testing.T) {
	for _, fail := range []bool{false, true} {
		name := "success"
		if fail {
			name = "device error"
		}
		t.Run(name, func(t *testing.T) {
			api, store, hub := newDeviceAdminAPI(t)
			store.ApplyReport("dev-1", "手机", &Report{Timestamp: nowMs(), Payload: ReportPayload{BatteryLevel: 50}})
			conn := &DeviceConn{DeviceID: "dev-1", DeviceName: "手机", wsConn: wsConn{send: make(chan []byte, 1)}}
			hub.deviceConns[conn.DeviceID] = conn
			rec := httptest.NewRecorder()
			req := httptest.NewRequest(http.MethodPost, "/measure", strings.NewReader(`{"device":"dev-1","measure":"heart_rate","timeout_ms":5000}`))
			done := make(chan struct{})
			go func() {
				api.handleMeasure(rec, req)
				close(done)
			}()
			var cmd deviceMsg
			select {
			case raw := <-conn.send:
				if err := json.Unmarshal(raw, &cmd); err != nil {
					t.Fatal(err)
				}
			case <-time.After(time.Second):
				t.Fatal("measurement command not sent")
			}
			if cmd.Type != "request_measure" || cmd.Measure != "heart_rate" || cmd.RequestID == "" {
				t.Fatalf("unexpected measurement command: %+v", cmd)
			}
			if fail {
				hub.handleDeviceMessage(conn, &deviceMsg{Type: "measure_error", RequestID: cmd.RequestID, Error: "手表未连接"})
			} else {
				hub.handleDeviceMessage(conn, &deviceMsg{Type: "report", RequestID: cmd.RequestID, Payload: &ReportPayload{BatteryLevel: 81}})
			}
			select {
			case <-done:
			case <-time.After(time.Second):
				t.Fatal("measurement response did not complete promptly")
			}
			var resp struct {
				OK         bool    `json:"ok"`
				Error      string  `json:"error"`
				DataSource string  `json:"data_source"`
				Report     *Report `json:"report"`
			}
			if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
				t.Fatal(err)
			}
			if rec.Code != http.StatusOK || resp.OK == fail || resp.Report == nil {
				t.Fatalf("unexpected response: status=%d body=%s", rec.Code, rec.Body.String())
			}
			if fail {
				if resp.Error != "手表未连接" || resp.DataSource != "cache" || resp.Report.Payload.BatteryLevel != 50 {
					t.Fatalf("unexpected failure response: %s", rec.Body.String())
				}
			} else if resp.Error != "" || resp.DataSource != "live" || resp.Report.RequestID != cmd.RequestID || resp.Report.Payload.BatteryLevel != 81 {
				t.Fatalf("unexpected success response: %s", rec.Body.String())
			}
			hub.mu.RLock()
			defer hub.mu.RUnlock()
			if len(hub.pending) != 0 || hub.measuring[conn.DeviceID] {
				t.Fatal("measurement pending request or device lock was not cleared")
			}
		})
	}
}
