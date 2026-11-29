import { Injectable, inject } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { Observable } from 'rxjs';

export interface BarrierStatusApiResponse {
  gateState: 'OPEN' | 'CLOSED';
  carAtGate: boolean;
  mqttConnected: boolean;
  updatedAt: string;
}

@Injectable({
  providedIn: 'root'
})
export class BarrierApiService {
  private readonly http = inject(HttpClient);
  private readonly apiUrl = 'http://localhost:8080/api/v1/barrier';

  getStatus(): Observable<BarrierStatusApiResponse> {
    return this.http.get<BarrierStatusApiResponse>(`${this.apiUrl}/status`);
  }

  open(): Observable<BarrierStatusApiResponse> {
    return this.http.post<BarrierStatusApiResponse>(`${this.apiUrl}/open`, {});
  }

  close(): Observable<BarrierStatusApiResponse> {
    return this.http.post<BarrierStatusApiResponse>(`${this.apiUrl}/close`, {});
  }
}
