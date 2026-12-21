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
import type {
  User,
  QueryUsersResponseBody,
  QueryUsersByGroupResponseBody,
} from "@camunda/camunda-api-zod-schemas/8.10";
import { ApiDefinition, unwrap } from "src/utility/api/request";
import { searchUser } from "src/utility/api/users";
import { usePagination } from "src/utility/api";
import { getApiBaseUrl } from "src/configuration/urlConfig";
import { mergeParams } from "src/utility/api/hooks/utils";

type UserWithId = User & { id: string };

type UseEnrichedUsersResult = {
  users: UserWithId[];
  loading: boolean;
  success: boolean;
  isFetching: boolean;
  isPlaceholderData: boolean;
  reload: QueryObserverBaseResult<
    QueryUsersResponseBody | QueryUsersByGroupResponseBody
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
 * Fetching user list using a provided api definition,
 * if isOIDC==true, fetch user details in a follow-up request
 * if isOIDC==false, substitute empty details.
 */
export function useEnrichedUsers<P>(
  parentType: string,
  apiDefinition: ApiDefinition<
    QueryUsersResponseBody | QueryUsersByGroupResponseBody,
    P
  >,
  params: P,
  isOIDC: boolean,
): UseEnrichedUsersResult {
  const { pageParams, page, setPageNumber, setPageSize, setSort, setSearch } =
    usePagination();

  const mergedParams = mergeParams(
    params as Record<string, unknown>,
    pageParams,
  ) as P;

  const membersQuery = useQuery({
    queryKey: ["enrichedMembers", parentType, mergedParams],
    placeholderData: keepPreviousData,
    queryFn: () => unwrap(apiDefinition(mergedParams)(getApiBaseUrl())),
  });

  const memberItems = membersQuery.data?.items ?? [];
  const usernames = memberItems.map(({ username }) => username);

  const usersQuery = useQuery({
    queryKey: ["enrichedMembers", "userDetails", usernames],
    queryFn: () => unwrap(searchUser({ usernames })(getApiBaseUrl())),
    enabled: !isOIDC && usernames.length > 0,
  });

  const users = useMemo<UserWithId[]>(() => {
    const items = membersQuery.data?.items ?? [];
    if (items.length === 0) return [];
    if (isOIDC) {
      return items.map(({ username }) => ({
        id: username,
        username,
        name: "",
        email: "",
      }));
    }
    const fullUsers = usersQuery.data?.items ?? [];
    return items.map((member) => {
      const user = fullUsers.find((u) => u.username === member.username);
      return {
        id: member.username,
        username: member.username,
        name: user?.name || "",
        email: user?.email || "",
      };
    });
  }, [membersQuery.data, isOIDC, usersQuery.data]);

  const loading =
    membersQuery.isLoading ||
    (!isOIDC && usernames.length > 0 && usersQuery.isLoading);

  const success =
    membersQuery.isSuccess &&
    (isOIDC || usernames.length === 0 || usersQuery.isSuccess);

  return {
    users,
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
