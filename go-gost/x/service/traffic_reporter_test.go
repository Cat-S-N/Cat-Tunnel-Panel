package service

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/go-gost/core/observer/stats"
	"github.com/go-gost/x/internal/util/crypto"
	xstats "github.com/go-gost/x/observer/stats"
)

func TestTrafficSamplerRetriesTheSameEncryptedSample(t *testing.T) {
	ctx := context.Background()
	meter := xstats.NewStats(false).(*xstats.Stats)
	start := time.Now().Add(-time.Minute)
	sampler := newTrafficSampler("102_2_0_tcp", start)
	const secret = "local-traffic-test"
	cipher, err := crypto.NewAESCrypto(secret)
	if err != nil {
		t.Fatal(err)
	}

	got := make(chan TrafficReportItem, 5)
	var received atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/flow/upload" || r.URL.Query().Get("secret") != secret {
			t.Error("unexpected report URL")
			http.Error(w, "bad report", http.StatusBadRequest)
			return
		}
		var wrapper struct {
			Encrypted bool   `json:"encrypted"`
			Data      string `json:"data"`
		}
		if err := json.NewDecoder(r.Body).Decode(&wrapper); err != nil || !wrapper.Encrypted {
			t.Errorf("expected encrypted JSON: %v", err)
			http.Error(w, "bad report", http.StatusBadRequest)
			return
		}
		clear, err := cipher.Decrypt(wrapper.Data)
		if err != nil {
			t.Error(err)
			http.Error(w, "bad report", http.StatusBadRequest)
			return
		}
		var sample TrafficReportItem
		if err := json.Unmarshal(clear, &sample); err != nil {
			t.Error(err)
			http.Error(w, "bad report", http.StatusBadRequest)
			return
		}
		got <- sample
		if received.Add(1) == 1 {
			// The server received the sample. Lose its response before the node sees an ACK.
			conn, _, err := w.(http.Hijacker).Hijack()
			if err != nil {
				t.Error(err)
				return
			}
			conn.Close()
			return
		}
		// The old panel returns the same plain "ok" for a JSON object with extra fields.
		w.Write([]byte("ok"))
	}))
	t.Cleanup(server.Close)
	oldReport, oldConfig, oldCipher := httpReportURL, configReportURL, httpAESCrypto
	t.Cleanup(func() { httpReportURL, configReportURL, httpAESCrypto = oldReport, oldConfig, oldCipher })
	SetHTTPReportURL(strings.TrimPrefix(server.URL, "http://"), secret)
	send := func(sample TrafficReportItem) (bool, error) { return sendTrafficReport(ctx, sample) }

	meter.Add(stats.KindInputBytes, 100)
	meter.Add(stats.KindOutputBytes, 13)
	if err := sampler.report(meter.TakeTraffic, send); err == nil {
		t.Fatal("expected the first acknowledgment to be lost")
	}
	meter.Add(stats.KindInputBytes, 40)
	meter.Add(stats.KindOutputBytes, 9)
	if err := sampler.report(meter.TakeTraffic, send); err != nil {
		t.Fatal(err)
	}
	if err := sampler.report(meter.TakeTraffic, send); err != nil {
		t.Fatal(err)
	}
	first, retry, next := <-got, <-got, <-got
	if first != retry || first.Seq != 1 || first.D != 100 || first.U != 13 || first.StartedAt != start.UnixMilli() {
		t.Fatalf("the retry changed the first sample: first=%+v retry=%+v", first, retry)
	}
	if next.Seq != 2 || next.Stream != first.Stream || next.StartedAt <= first.StartedAt || next.D != 40 || next.U != 9 {
		t.Fatalf("bytes collected during retry must appear in the next sample: %+v", next)
	}
	if err := sampler.report(meter.TakeTraffic, send); err != nil || len(got) != 0 {
		t.Fatalf("empty interval was unexpectedly reported: %v", err)
	}
	meter.Reset()
	recreated := newTrafficSampler("102_2_0_tcp", time.Now())
	meter.Add(stats.KindInputBytes, 2)
	if err := recreated.report(meter.TakeTraffic, send); err != nil {
		t.Fatal(err)
	}
	fresh := <-got
	if fresh.Seq != 1 || fresh.Stream == first.Stream || fresh.D != 2 || fresh.U != 0 {
		t.Fatalf("fresh service has wrong stream or counts: %+v", fresh)
	}
}

func TestTakeTrafficWithConcurrentWrites(t *testing.T) {
	meter := xstats.NewStats(false).(*xstats.Stats)
	const writes = 20000
	var ready sync.WaitGroup
	ready.Add(1)
	done := make(chan struct{})
	go func() {
		ready.Done()
		for i := 0; i < writes; i++ {
			meter.Add(stats.KindInputBytes, 3)
			meter.Add(stats.KindOutputBytes, 1)
		}
		close(done)
	}()
	ready.Wait()
	var totalD, totalU uint64
	for {
		select {
		case <-done:
			down, up := meter.TakeTraffic()
			totalD += down
			totalU += up
			if totalD != 3*writes || totalU != writes {
				t.Fatalf("concurrent writes lost or duplicated: down=%d up=%d", totalD, totalU)
			}
			return
		default:
			down, up := meter.TakeTraffic()
			totalD += down
			totalU += up
		}
	}
}
