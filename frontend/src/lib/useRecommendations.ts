"use client";

import { useAuth } from "@/contexts/AuthContext";

export function useRecommendations(): boolean {
  return useAuth().config?.recommendationsEnabled === true;
}
