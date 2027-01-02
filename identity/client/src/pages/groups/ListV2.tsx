/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import { FC, useMemo } from "react";
import { Pencil, Trash2 } from "@camunda/design-system/icons";
import { useQuery } from "@tanstack/react-query";
import useTranslate from "src/utility/localization";
import { useClampPageNumber, usePagination } from "src/utility/api";
import { groupQueries } from "src/utility/api/groups/queries";
import Page, { PageHeader } from "src/components/layoutV2/Page";
import EntityList from "src/components/entityListV2";
import { useNavigate } from "react-router-dom";
import { TranslatedErrorInlineNotification } from "src/components/notificationsV2/InlineNotification";
import useModal, { useEntityModal } from "src/components/modalV2/useModal";
import EditModal from "src/pages/groups/modalsV2/EditModal";
import DeleteModal from "src/pages/groups/modalsV2/DeleteModal";
import AddModal from "src/pages/groups/modalsV2/AddModal";
import PageEmptyState from "src/components/layoutV2/PageEmptyState";
import { useListPollingReload } from "src/utility/hooks/useListPollingReload";
import type { Group } from "@camunda/camunda-api-zod-schemas/8.10";

const addGroupId = <T extends { items: Group[] }>(data: T) => ({
  ...data,
  items: data.items.map((item) => ({ ...item, id: item.groupId })),
});

const List: FC = () => {
  const { t } = useTranslate("groups");
  const navigate = useNavigate();
  const noop = () => {};

  const { pageParams, page, search, ...paginationCallbacks } = usePagination();
  const {
    data: groupSearchResults,
    isLoading: loading,
    isSuccess: success,
    isPlaceholderData,
    refetch: reload,
    isFetching,
  } = useQuery({
    ...groupQueries.search(pageParams),
    select: addGroupId,
  });

  const headers = useMemo(
    () => [
      { header: t("groupId"), key: "groupId" as const, isSortable: true },
      { header: t("groupName"), key: "name" as const, isSortable: true },
    ],
    [t],
  );

  const { startPolling } = useListPollingReload(
    reload,
    groupSearchResults?.items ?? [],
    "groupId",
    groupSearchResults?.page?.totalItems,
  );

  const [addGroup, addModal] = useModal(AddModal, () => startPolling(1));
  const [updateGroup, editModal] = useEntityModal(EditModal, noop);
  const [deleteGroup, deleteModal] = useEntityModal(DeleteModal, () =>
    startPolling(-1),
  );
  const showDetails = ({ groupId }: Group) => navigate(groupId);

  useClampPageNumber(
    page,
    paginationCallbacks.setPageNumber,
    groupSearchResults?.page?.totalItems,
    isFetching,
  );

  const shouldShowEmptyState =
    success &&
    !isPlaceholderData &&
    !search &&
    !groupSearchResults?.page?.totalItems;

  const pageHeader = (
    <PageHeader
      title={t("groups")}
      linkText={t("groups").toLowerCase()}
      docsLinkPath="/components/admin/group/"
      shouldShowDocumentationLink={!shouldShowEmptyState}
    />
  );

  if (shouldShowEmptyState) {
    return (
      <Page>
        {pageHeader}
        <PageEmptyState
          resourceTypeTranslationKey={"group"}
          docsLinkPath="/components/admin/group/"
          handleClick={addGroup}
        />
        {addModal}
      </Page>
    );
  }
  return (
    <Page>
      {pageHeader}
      <EntityList
        data={groupSearchResults == null ? [] : groupSearchResults.items}
        headers={headers}
        onEntityClick={showDetails}
        addEntityLabel={t("createGroup")}
        onAddEntity={addGroup}
        loading={
          loading ||
          (isPlaceholderData && !groupSearchResults?.page?.totalItems)
        }
        menuItems={[
          { label: t("edit"), icon: Pencil, onClick: updateGroup },
          {
            label: t("delete"),
            icon: Trash2,
            isDangerous: true,
            onClick: deleteGroup,
          },
        ]}
        searchPlaceholder={t("searchByGroupId")}
        searchKey="groupId"
        page={{ ...page, ...groupSearchResults?.page }}
        {...paginationCallbacks}
      />
      {!loading && !success && (
        <TranslatedErrorInlineNotification
          title={t("groupsListCouldNotLoad")}
          actionButton={{
            label: t("retry"),
            onClick: () => {
              void reload();
            },
          }}
        />
      )}
      <>
        {addModal}
        {editModal}
        {deleteModal}
      </>
    </Page>
  );
};

export default List;
