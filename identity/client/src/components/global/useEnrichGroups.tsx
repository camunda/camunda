/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { useMemo } from "react";
import {
  keepPreviousData,
  useQuery,
  type QueryObserverBaseResult,
} from "@tanstack/react-query";
import { ApiDefinition, unwrap } from "src/utility/api/request";
import { searchGroups } from "src/utility/api/groups";
import { usePagination } from "src/utility/api";
import { mergeParams } from "src/utility/api/hooks/utils";
import { getApiBaseUrl } from "src/configuration/urlConfig";
import type {
  QueryGroupsResponseBody,
  QueryGroupsByRoleResponseBody,
  Group,
} from "@camunda/camunda-api-zod-schemas/8.10";

type GroupWithId = Group & { id: string };

type UseEnrichedGroupsResult = {
  groups: GroupWithId[];
  loading: boolean;
  success: boolean;
  isFetching: boolean;
  isPlaceholderData: boolean;
  reload: QueryObserverBaseResult<
    QueryGroupsResponseBody | QueryGroupsByRoleResponseBody
  >["refetch"];
  paginationProps: {
    page: { pageNumber: number; pageSize: number; totalItems?: number };
    setPageNumber: (page: number) => void;
    setPageSize: (size: number) => void;
    setSort: ReturnType<typeof usePagination>["setSort"];
    setSearch: ReturnType<typeof usePagination>["setSearch"];
  };
};

/**
 * Fetching group list using a provided api definition,
 * if isCamundaGroupsEnabled==true, fetch group details in a follow-up request
 * if isCamundaGroupsEnabled==false, substitute empty details.
 */
export function useEnrichedGroups<P>(
  parentType: string,
  apiDefinition: ApiDefinition<
    QueryGroupsResponseBody | QueryGroupsByRoleResponseBody,
    P
  >,
  params: P,
  isCamundaGroupsEnabled: boolean,
): UseEnrichedGroupsResult {
  const { pageParams, page, setPageNumber, setPageSize, setSort, setSearch } =
    usePagination();

  const mergedParams = mergeParams(
    params as Record<string, unknown>,
    pageParams,
  ) as P;

  const membersQuery = useQuery({
    queryKey: ["enrichedGroups", parentType, mergedParams],
    placeholderData: keepPreviousData,
    queryFn: () => unwrap(apiDefinition(mergedParams)(getApiBaseUrl())),
  });

  const members = membersQuery.data?.items ?? [];
  const groupIds = members.map(({ groupId }) => groupId);

  const groupsQuery = useQuery({
    queryKey: ["enrichedGroups", "groupDetails", groupIds],
    queryFn: () => unwrap(searchGroups({ groupIds })(getApiBaseUrl())),
    enabled: isCamundaGroupsEnabled && groupIds.length > 0,
  });

  const groups = useMemo<GroupWithId[]>(() => {
    const items = membersQuery.data?.items ?? [];
    if (items.length === 0) return [];
    if (!isCamundaGroupsEnabled) {
      return items.map(({ groupId }) => ({
        id: groupId,
        groupId,
        name: "",
        description: "",
      }));
    }
    const fullGroups = groupsQuery.data?.items ?? [];
    return items.map((member) => {
      const group = fullGroups.find((g) => g.groupId === member.groupId);
      return {
        id: member.groupId,
        groupId: member.groupId,
        name: group?.name || "",
        description: group?.description || "",
      };
    });
  }, [membersQuery.data, isCamundaGroupsEnabled, groupsQuery.data]);

  const loading =
    membersQuery.isLoading ||
    (isCamundaGroupsEnabled && groupIds.length > 0 && groupsQuery.isLoading);

  const success =
    membersQuery.isSuccess &&
    (!isCamundaGroupsEnabled || groupIds.length === 0 || groupsQuery.isSuccess);

  return {
    groups,
    loading,
    success,
    isFetching: membersQuery.isFetching,
    isPlaceholderData: membersQuery.isPlaceholderData,
    reload: membersQuery.refetch,
    paginationProps: {
      page: { ...page, ...membersQuery.data?.page },
      setPageNumber,
      setPageSize,
      setSort,
      setSearch,
    },
  };
}
